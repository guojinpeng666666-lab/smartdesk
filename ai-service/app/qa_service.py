"""企业知识库 RAG 问答服务核心逻辑（防幻觉三件套 + 引用溯源）。"""

from __future__ import annotations

import os
import re
from pathlib import Path
from typing import Any, Protocol

import httpx
from pydantic import BaseModel, Field

from app.ingest import Embedder, query_collection

REFUSAL_ANSWER = "知识库中没有相关内容"

SYSTEM_PROMPT = (
    "你是企业 IT 帮助台知识库问答助手。请严格遵守以下规则：\n"
    "1. 只能依据下方「参考资料」中给出的内容回答用户问题，严禁编造、猜测或补充资料以外的命令、参数、流程或政策。\n"
    "2. 采用要点式精简回答，直接列出关键排查步骤、命令和判断标准，并在对应句末用资料编号标注引用，例如 [1] 或 [1][2]。\n"
    "3. 如果「参考资料」与用户问题无关，或资料中缺少足以直接回答该问题的依据（哪怕同属 IT 领域但主题不同），"
    f"请不要强行作答，直接原样回复：{REFUSAL_ANSWER}"
)


class QaRequest(BaseModel):
    """问答请求体。"""

    question: str = Field(..., min_length=1, description="用户提问内容")


class CitationItem(BaseModel):
    """单条引用来源信息。"""

    index: int
    file: str
    heading: str
    similarity: float


class QaResponse(BaseModel):
    """问答响应体，满足 {answer, citations[], refused, reason} 并附带模型与最高相似度。"""

    answer: str
    citations: list[CitationItem]
    refused: bool
    reason: str | None = None
    model: str
    max_similarity: float = 0.0


class ReindexRequest(BaseModel):
    """索引重建请求体；file_paths 为空（None）时扫描默认知识库目录。"""

    file_paths: list[str] | None = None


class ReindexResponse(BaseModel):
    """索引重建响应体。"""

    status: str
    files_count: int
    chunks_count: int
    collection: str
    files: list[str]


class Retriever(Protocol):
    """检索器协议，便于在离线测试中注入 mock。"""

    def retrieve(self, question: str, top_k: int) -> list[dict[str, Any]]:
        ...


class LLMGenerator(Protocol):
    """大模型生成协议，便于在离线测试中注入 mock。"""

    model: str

    def generate(self, system_prompt: str, user_prompt: str) -> str:
        ...


class ChromaRetriever:
    """基于本地 BAAI/bge-small-zh-v1.5 与 Chroma 集合的默认检索器。"""

    def __init__(
        self,
        persist_dir: Path,
        collection_name: str,
        embedder: Embedder,
    ) -> None:
        self.persist_dir = persist_dir
        self.collection_name = collection_name
        self.embedder = embedder

    def retrieve(self, question: str, top_k: int) -> list[dict[str, Any]]:
        return query_collection(
            question=question,
            persist_dir=self.persist_dir,
            collection_name=self.collection_name,
            embedder=self.embedder,
            top_k=top_k,
        )


class MagpieLLMClient:
    """调用本地 Magpie OpenAI 兼容网关的生成器（默认 DeepSeek-V4-Flash）。"""

    def __init__(
        self,
        base_url: str,
        model: str = "amd-tokenlab/DeepSeek-V4-Flash",
        api_key_env: str = "AI_GATEWAY_API_KEY",
        fallback_api_key_env: str = "MAGPIE_API_KEY",
        timeout_seconds: float = 45.0,
        max_tokens: int = 1024,
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self.model = model
        self.api_key_env = api_key_env
        self.fallback_api_key_env = fallback_api_key_env
        self.timeout_seconds = timeout_seconds
        self.max_tokens = max_tokens

    def generate(self, system_prompt: str, user_prompt: str) -> str:
        headers: dict[str, str] = {"Content-Type": "application/json"}
        api_key = (
            os.environ.get(self.api_key_env, "").strip()
            or os.environ.get(self.fallback_api_key_env, "").strip()
        )
        if api_key:
            headers["Authorization"] = f"Bearer {api_key}"

        payload = {
            "model": self.model,
            "messages": [
                {"role": "system", "content": system_prompt},
                {"role": "user", "content": user_prompt},
            ],
            "temperature": 0.1,
            "max_tokens": self.max_tokens,
        }
        url = f"{self.base_url}/chat/completions"
        with httpx.Client(timeout=self.timeout_seconds) as client:
            resp = client.post(url, json=payload, headers=headers)
            resp.raise_for_status()
            data = resp.json()

        choices = data.get("choices") or []
        if not choices:
            raise RuntimeError(f"网关响应缺少 choices: {data}")
        message = choices[0].get("message") or {}
        content = (message.get("content") or "").strip()
        if not content:
            raise RuntimeError(f"网关返回空内容: {data}")
        return content


def build_rag_prompt(
    question: str,
    hits: list[dict[str, Any]],
) -> tuple[str, list[CitationItem]]:
    """将检索到的 chunk 按 [1][2]... 编号拼装为提示词和引用列表。"""
    context_blocks: list[str] = []
    citations: list[CitationItem] = []
    for idx, hit in enumerate(hits, start=1):
        meta = hit.get("metadata") or {}
        file_name = str(meta.get("file") or "unknown")
        heading = str(meta.get("heading") or "未知章节")
        similarity = float(hit.get("similarity", 0.0))
        text = str(hit.get("text") or "").strip()
        context_blocks.append(f"[{idx}] 来源文件：{file_name} | 标题：{heading}\n{text}")
        citations.append(
            CitationItem(
                index=idx,
                file=file_name,
                heading=heading,
                similarity=round(similarity, 6),
            )
        )

    user_prompt = (
        "参考资料：\n\n"
        + "\n\n---\n\n".join(context_blocks)
        + f"\n\n用户问题：{question}\n\n"
        + "请严格仅基于上述参考资料作答，并在答案中标注引用编号（如 [1]）；若资料无法直接回答问题，请回复："
        + REFUSAL_ANSWER
    )
    return user_prompt, citations


def is_model_refusal(answer: str) -> bool:
    """判断生成模型是否执行了无依据拒答。"""
    normalized = re.sub(r"\s+", "", answer)
    has_citation = bool(re.search(r"\[\d+\]", answer))
    return REFUSAL_ANSWER in normalized and not has_citation


def extract_cited_indices(answer: str) -> list[int]:
    """提取答案中出现的引用编号列表。"""
    return [int(m) for m in re.findall(r"\[(\d+)\]", answer)]

