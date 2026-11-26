"""文档加载、Markdown 标题层级切分与 Chroma 向量入库/检索模块（改造自 ragdesk）。"""

from __future__ import annotations

import os
import re
import threading
from dataclasses import dataclass
from pathlib import Path
from typing import Any, Protocol

import yaml

# 默认使用国内 HuggingFace 镜像下载模型，避免网络阻塞
os.environ.setdefault("HF_ENDPOINT", "https://hf-mirror.com")

_CHROMA_LOCK = threading.RLock()
_CHROMA_CLIENTS: dict[str, Any] = {}


def get_chroma_client(persist_dir: str | Path) -> Any:
    """线程安全地获取并缓存 Chroma PersistentClient，避免并发首次初始化触发 KeyError。"""
    import chromadb

    persist_path = Path(persist_dir).resolve()
    persist_path.mkdir(parents=True, exist_ok=True)
    key = str(persist_path)
    with _CHROMA_LOCK:
        client = _CHROMA_CLIENTS.get(key)
        if client is None:
            client = chromadb.PersistentClient(path=key)
            _CHROMA_CLIENTS[key] = client
        return client

HEADING_RE = re.compile(r"^(#{1,6})\s+(.+?)\s*#*\s*$")
FENCE_RE = re.compile(r"^(`{3,}|~{3,})")
DEFAULT_CONFIG_PATH = Path(__file__).resolve().parent.parent / "config.yaml"
DEFAULT_BGE_QUERY_INSTRUCTION = "为这个句子生成表示以用于检索相关文章："


class Embedder(Protocol):
    """向量化器协议，便于在离线单测中替换或注入。"""

    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        ...

    def embed_query(self, query: str) -> list[float]:
        ...


class LocalBgeEmbedder:
    """基于 sentence-transformers 的本地 BAAI/bge-small-zh-v1.5 向量化器。"""

    def __init__(
        self,
        model_name: str = "BAAI/bge-small-zh-v1.5",
        query_instruction: str = DEFAULT_BGE_QUERY_INSTRUCTION,
        normalize: bool = True,
    ) -> None:
        from sentence_transformers import SentenceTransformer

        self.model_name = model_name
        self.query_instruction = query_instruction
        self.normalize = normalize
        # 优先离线加载本地缓存，未命中时再走镜像下载
        try:
            self._model = SentenceTransformer(model_name, local_files_only=True)
        except Exception:
            self._model = SentenceTransformer(model_name)

    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        """将文档 chunk 列表编码为向量列表。"""
        if not texts:
            return []
        vectors = self._model.encode(
            texts,
            normalize_embeddings=self.normalize,
            show_progress_bar=False,
        )
        return vectors.tolist()

    def embed_query(self, query: str) -> list[float]:
        """将查询问题编码为向量；BGE 中文检索模型对短查询拼接检索指令。"""
        text = f"{self.query_instruction}{query}" if self.query_instruction else query
        vector = self._model.encode(
            text,
            normalize_embeddings=self.normalize,
            show_progress_bar=False,
        )
        return vector.tolist()


def load_config(config_path: str | Path | None = None) -> dict[str, Any]:
    """读取 YAML 配置文件。"""
    path = Path(config_path) if config_path else DEFAULT_CONFIG_PATH
    if not path.exists():
        return {}
    with path.open("r", encoding="utf-8") as f:
        return yaml.safe_load(f) or {}


@dataclass
class Chunk:
    """表示单个切分后的文本块及其元数据。"""

    text: str
    metadata: dict[str, Any]


@dataclass
class _Section:
    """内部使用的 Markdown 标题节结构。"""

    heading_path: str
    body: str


def _parse_markdown_sections(markdown_text: str, fallback_title: str) -> list[_Section]:
    """按 Markdown 标题层级解析文档，忽略代码块内的 `#` 注释行。"""
    lines = markdown_text.splitlines()
    heading_stack: list[tuple[int, str]] = []
    current_lines: list[str] = []
    sections: list[_Section] = []
    in_fence = False
    fence_char = ""

    def flush_current() -> None:
        body = "\n".join(current_lines).strip()
        if not body:
            return
        heading_path = (
            " > ".join(title for _, title in heading_stack)
            if heading_stack
            else fallback_title
        )
        sections.append(_Section(heading_path=heading_path, body=body))

    for line in lines:
        stripped = line.lstrip()
        fence_match = FENCE_RE.match(stripped)
        if fence_match:
            marker = fence_match.group(1)
            if not in_fence:
                in_fence = True
                fence_char = marker[0]
            elif marker[0] == fence_char:
                in_fence = False
                fence_char = ""
            current_lines.append(line)
            continue

        if not in_fence:
            heading_match = HEADING_RE.match(stripped)
            if heading_match:
                flush_current()
                current_lines = []
                level = len(heading_match.group(1))
                title = heading_match.group(2).strip()
                while heading_stack and heading_stack[-1][0] >= level:
                    heading_stack.pop()
                heading_stack.append((level, title))
                continue

        current_lines.append(line)

    flush_current()
    return sections


def _split_long_unit(text: str, max_len: int) -> list[str]:
    """将超过 max_len 的单个文本单元按换行或句末标点切分。"""
    if len(text) <= max_len:
        return [text]

    if "\n" in text:
        parts: list[str] = []
        buf = ""
        for line in text.splitlines():
            candidate = f"{buf}\n{line}" if buf else line
            if len(candidate) <= max_len:
                buf = candidate
            else:
                if buf:
                    parts.append(buf)
                if len(line) <= max_len:
                    buf = line
                else:
                    parts.extend(_split_by_sentence_or_char(line, max_len))
                    buf = ""
        if buf:
            parts.append(buf)
        return parts

    return _split_by_sentence_or_char(text, max_len)


def _split_by_sentence_or_char(text: str, max_len: int) -> list[str]:
    """按中文/英文句子边界或定长切分超长单行文本。"""
    sentence_parts = re.split(r"(?<=[。！？；.!?;])\s*", text)
    results: list[str] = []
    buf = ""
    for seg in sentence_parts:
        if not seg:
            continue
        if len(seg) > max_len:
            if buf:
                results.append(buf)
                buf = ""
            for i in range(0, len(seg), max_len):
                results.append(seg[i : i + max_len])
            continue
        candidate = f"{buf}{seg}" if buf else seg
        if len(candidate) <= max_len:
            buf = candidate
        else:
            if buf:
                results.append(buf)
            buf = seg
    if buf:
        results.append(buf)
    return results


def _split_section_body(
    body: str,
    prefix: str,
    target_min: int,
    max_chars: int,
    overlap: int,
) -> list[str]:
    """将单个标题节正文切分为带前缀且长度不超过 max_chars 的 chunk 文本列表。"""
    prefix_len = len(prefix)
    if prefix_len >= max_chars - 80:
        prefix = prefix[: max(0, max_chars - 100)] + "\n"
        prefix_len = len(prefix)

    max_body = max_chars - prefix_len
    if overlap >= max_body:
        overlap = max(0, max_body // 4)

    paragraphs = [p.strip() for p in re.split(r"\n{2,}", body) if p.strip()]
    units: list[tuple[str, str]] = []
    for p_idx, para in enumerate(paragraphs):
        sep_p = "\n\n" if p_idx > 0 else ""
        if len(para) <= max_body // 2:
            units.append((sep_p, para))
        else:
            sub_parts = _split_long_unit(para, max_body // 2 if "\n" in para else max_body)
            for s_idx, sub in enumerate(sub_parts):
                units.append((sep_p if s_idx == 0 else "\n", sub))

    if not units:
        return []

    chunks: list[str] = []
    cur_body = ""

    for sep_hint, unit in units:
        sep = sep_hint if cur_body else ""
        candidate = f"{cur_body}{sep}{unit}"
        if len(candidate) <= max_body:
            cur_body = candidate
            continue

        if cur_body:
            chunks.append(f"{prefix}{cur_body}")
            tail = cur_body[-overlap:].lstrip() if overlap > 0 else ""
            if tail and len(tail) + 1 + len(unit) <= max_body:
                cur_body = f"{tail}\n{unit}"
            elif tail:
                avail = max_body - len(unit) - 1
                cur_body = f"{tail[-avail:]}\n{unit}" if avail >= 10 else unit
            else:
                cur_body = unit
        else:
            cur_body = unit

    if cur_body:
        chunks.append(f"{prefix}{cur_body}")

    if len(chunks) >= 2:
        last_body = chunks[-1][prefix_len:]
        prev_full = chunks[-2]
        if len(last_body) < max(60, target_min // 4):
            prev_body = prev_full[prefix_len:]
            overlap_part = prev_body[-overlap:].lstrip() if overlap > 0 else ""
            dedup_last = (
                last_body[len(overlap_part) :].lstrip()
                if overlap_part and last_body.startswith(overlap_part)
                else last_body
            )
            merged = f"{prev_full}\n{dedup_last}" if dedup_last else prev_full
            if len(merged) <= max_chars:
                chunks[-2] = merged
                chunks.pop()

    return chunks


def _merge_heading_paths(paths: list[str]) -> str:
    """合并相邻短节的标题路径。"""
    if len(paths) == 1:
        return paths[0]
    first_parts = paths[0].split(" > ")
    last_parts = paths[-1].split(" > ")
    if len(first_parts) >= 2 and first_parts[:-1] == last_parts[:-1]:
        parent = " > ".join(first_parts[:-1])
        leaves = [p.split(" > ")[-1] for p in paths]
        return f"{parent} > {' / '.join(leaves)}"
    return " / ".join(dict.fromkeys(paths))


def split_markdown(
    markdown_text: str,
    file_name: str,
    target_min: int = 400,
    target_max: int = 600,
    overlap: int = 50,
) -> list[Chunk]:
    """将单篇 Markdown 文本按标题层级切分为 Chunk 列表。"""
    if target_max <= 0:
        raise ValueError("target_max 必须大于 0")
    if overlap < 0 or overlap >= target_max:
        raise ValueError("overlap 必须在 [0, target_max) 范围内")

    fallback_title = Path(file_name).stem
    raw_sections = _parse_markdown_sections(markdown_text, fallback_title=fallback_title)
    if not raw_sections:
        return []

    merged_groups: list[tuple[str, str]] = []
    acc_headings: list[str] = []
    acc_bodies: list[str] = []

    def current_rendered_len(headings: list[str], bodies: list[str]) -> int:
        if not headings:
            return 0
        h_str = _merge_heading_paths(headings)
        prefix = f"【{h_str}】\n"
        return len(prefix) + len("\n\n".join(bodies))

    for sec in raw_sections:
        if not acc_headings:
            acc_headings = [sec.heading_path]
            acc_bodies = [sec.body]
            continue

        cur_len = current_rendered_len(acc_headings, acc_bodies)
        cand_headings = acc_headings + [sec.heading_path]
        cand_bodies = acc_bodies + [sec.body]
        cand_len = current_rendered_len(cand_headings, cand_bodies)

        if cur_len < target_min and cand_len <= target_max:
            acc_headings = cand_headings
            acc_bodies = cand_bodies
        else:
            merged_groups.append(
                (_merge_heading_paths(acc_headings), "\n\n".join(acc_bodies))
            )
            acc_headings = [sec.heading_path]
            acc_bodies = [sec.body]

    if acc_headings:
        merged_groups.append(
            (_merge_heading_paths(acc_headings), "\n\n".join(acc_bodies))
        )

    if len(merged_groups) >= 2:
        last_h, last_b = merged_groups[-1]
        prev_h, prev_b = merged_groups[-2]
        comb_h = _merge_heading_paths([prev_h, last_h])
        comb_b = f"{prev_b}\n\n{last_b}"
        if len(f"【{comb_h}】\n{comb_b}") <= target_max:
            merged_groups[-2] = (comb_h, comb_b)
            merged_groups.pop()

    chunks: list[Chunk] = []
    for heading_path, body in merged_groups:
        prefix = f"【{heading_path}】\n"
        texts = _split_section_body(
            body=body,
            prefix=prefix,
            target_min=target_min,
            max_chars=target_max,
            overlap=overlap,
        )
        for text in texts:
            chunk_idx = len(chunks)
            chunks.append(
                Chunk(
                    text=text,
                    metadata={
                        "file": file_name,
                        "heading": heading_path,
                        "chunk_index": chunk_idx,
                    },
                )
            )

    return chunks


def resolve_kb_files(docs_dir: Path, file_paths: list[str] | None) -> list[Path]:
    """解析本次需要建立索引的 Markdown 文件列表。

    - file_paths 为 None 时：扫描 docs_dir 下的全部 .md 文件。
    - file_paths 不为 None 时：仅解析清单中指定的上线文档（允许传入 'docs/kb/xxx.md' 或文件名 'xxx.md'）。
      全部限定在 docs_dir 目录之内，防止路径穿越并确保下线文档不被误入库。
    """
    root = docs_dir.resolve()
    if file_paths is None:
        if not root.exists():
            raise FileNotFoundError(f"知识库目录不存在: {root}")
        return sorted(root.glob("*.md"))

    if not file_paths:
        return []

    if not root.exists():
        raise FileNotFoundError(f"知识库目录不存在: {root}")

    resolved: list[Path] = []
    seen: set[Path] = set()
    for raw in file_paths:
        raw_str = raw.strip()
        if not raw_str:
            continue
        p = Path(raw_str)
        if p.is_absolute():
            candidate = p.resolve()
        else:
            # 兼容 Java 侧保存的 'docs/kb/xxx.md' 相对路径以及纯文件名 'xxx.md'
            candidate = (root / p.name).resolve() if p.as_posix().startswith("docs/kb/") else (root / p).resolve()

        if not candidate.is_relative_to(root):
            raise ValueError(f"非法知识库文件路径（超出知识库目录）: {raw_str}")
        if candidate.suffix.lower() != ".md":
            raise ValueError(f"仅支持索引 .md 文件: {raw_str}")
        if not candidate.exists() or not candidate.is_file():
            raise FileNotFoundError(f"知识库文件不存在: {raw_str}")
        if candidate not in seen:
            seen.add(candidate)
            resolved.append(candidate)

    return resolved


def reindex_to_chroma(
    docs_dir: str | Path,
    persist_dir: str | Path,
    collection_name: str = "smartdesk_kb",
    file_paths: list[str] | None = None,
    embedder: Embedder | None = None,
    target_min: int = 400,
    target_max: int = 600,
    overlap: int = 50,
    batch_size: int = 64,
) -> dict[str, Any]:
    """重建 Chroma 向量索引，支持按上线文档路径清单精确入库。"""
    import chromadb

    docs_root = Path(docs_dir)
    md_files = resolve_kb_files(docs_root, file_paths)

    chunks: list[Chunk] = []
    for md_file in md_files:
        content = md_file.read_text(encoding="utf-8")
        chunks.extend(
            split_markdown(
                markdown_text=content,
                file_name=md_file.name,
                target_min=target_min,
                target_max=target_max,
                overlap=overlap,
            )
        )

    persist_path = Path(persist_dir)
    client = get_chroma_client(persist_path)

    with _CHROMA_LOCK:
        existing_names = {c.name for c in client.list_collections()}
        if collection_name in existing_names:
            client.delete_collection(name=collection_name)

        collection = client.create_collection(
            name=collection_name,
            metadata={"hnsw:space": "cosine"},
        )

        if chunks:
            active_embedder = embedder or LocalBgeEmbedder()
            for start in range(0, len(chunks), batch_size):
                batch = chunks[start : start + batch_size]
                texts = [c.text for c in batch]
                metadatas = [c.metadata for c in batch]
                ids = [f"{c.metadata['file']}::{c.metadata['chunk_index']}" for c in batch]
                embeddings = active_embedder.embed_documents(texts)
                collection.add(
                    ids=ids,
                    documents=texts,
                    metadatas=metadatas,
                    embeddings=embeddings,
                )

    return {
        "files_count": len(md_files),
        "chunks_count": len(chunks),
        "files": [f.name for f in md_files],
    }


def query_collection(
    question: str,
    persist_dir: str | Path,
    collection_name: str = "smartdesk_kb",
    embedder: Embedder | None = None,
    top_k: int = 4,
) -> list[dict[str, Any]]:
    """检索指定 Chroma 集合，集合不存在或为空时安全返回空列表。"""
    import chromadb

    persist_path = Path(persist_dir)
    if not persist_path.exists():
        return []

    client = get_chroma_client(persist_path)
    with _CHROMA_LOCK:
        existing_names = {c.name for c in client.list_collections()}
        if collection_name not in existing_names:
            return []

        collection = client.get_collection(name=collection_name)
        total = collection.count()
        if total == 0:
            return []

        active_embedder = embedder or LocalBgeEmbedder()
        query_vec = active_embedder.embed_query(question)

        raw = collection.query(
            query_embeddings=[query_vec],
            n_results=min(top_k, total),
            include=["documents", "metadatas", "distances"],
        )
    docs = (raw.get("documents") or [[]])[0]
    metas = (raw.get("metadatas") or [[]])[0]
    dists = (raw.get("distances") or [[]])[0]

    hits: list[dict[str, Any]] = []
    for doc, meta, dist in zip(docs, metas, dists):
        similarity = 1.0 - float(dist)
        hits.append(
            {
                "text": doc,
                "metadata": meta or {},
                "distance": float(dist),
                "similarity": round(similarity, 6),
            }
        )
    return hits

