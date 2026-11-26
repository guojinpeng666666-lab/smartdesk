"""模块 4 离线单元测试：切分、按上线清单重建索引、防幻觉三件套（阈值拒答/生成拒答/引用校验）。"""

from __future__ import annotations

import math
from pathlib import Path
from typing import Any

from fastapi.testclient import TestClient

from app.ingest import split_markdown
from app.main import create_app
from app.qa_service import REFUSAL_ANSWER


class FakeEmbedder:
    """确定性关键词向量器，用于离线验证 Chroma 建库与检索。"""

    def _vec(self, text: str) -> list[float]:
        dims = [
            float("vpn" in text.lower() or "619" in text or "ssl" in text.lower()),
            float("wifi" in text.lower() or "802.1x" in text.lower()),
            float("密码" in text or "锁定" in text or "ad" in text.lower()),
            0.05,
        ]
        norm = math.sqrt(sum(v * v for v in dims)) or 1.0
        return [v / norm for v in dims]

    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        return [self._vec(t) for t in texts]

    def embed_query(self, query: str) -> list[float]:
        return self._vec(query)


class FakeRetriever:
    """可编程模拟检索器。"""

    def __init__(self, hits: list[dict[str, Any]]) -> None:
        self._hits = hits

    def retrieve(self, question: str, top_k: int) -> list[dict[str, Any]]:
        return self._hits[:top_k]


class SpyLLM:
    """可编程模拟大模型客户端，记录调用次数。"""

    def __init__(self, reply: str) -> None:
        self.model = "amd-tokenlab/DeepSeek-V4-Flash"
        self.reply = reply
        self.calls = 0

    def generate(self, system_prompt: str, user_prompt: str) -> str:
        self.calls += 1
        return self.reply


def test_split_markdown_produces_titled_chunks() -> None:
    md = "# VPN 故障\n\n## 错误 619\n\n检查客户端端口与本地防火墙配置。\n"
    chunks = split_markdown(md, file_name="vpn.md")
    assert len(chunks) == 1
    assert "VPN 故障 > 错误 619" in chunks[0].text
    assert chunks[0].metadata["file"] == "vpn.md"


def test_reindex_filters_only_online_files_and_supports_empty_list(tmp_path: Path) -> None:
    kb_dir = tmp_path / "kb"
    kb_dir.mkdir()
    (kb_dir / "online_vpn.md").write_text("# VPN\n\nSSL VPN 连接报错 619 排查步骤。", encoding="utf-8")
    (kb_dir / "offline_secret.md").write_text("# 下线文档\n\nWiFi 802.1X 证书配置。", encoding="utf-8")
    chroma_dir = tmp_path / "chroma"

    app = create_app(
        embedder=FakeEmbedder(),
        llm_client=SpyLLM("请检查 VPN 配置 [1]。"),
        docs_dir=kb_dir,
        persist_dir=chroma_dir,
    )
    with TestClient(app) as client:
        # 1. 传入上线清单，仅索引 online_vpn.md（下线文档虽在目录中但不被索引）
        resp = client.post("/api/kb/reindex", json={"file_paths": ["docs/kb/online_vpn.md"]})
        assert resp.status_code == 200
        data = resp.json()
        assert data["files_count"] == 1
        assert data["files"] == ["online_vpn.md"]
        assert data["chunks_count"] >= 1

        # 2. 检索命中上线文档
        qa_hit = client.post("/api/qa", json={"question": "VPN 连不上"})
        assert qa_hit.status_code == 200
        hit_body = qa_hit.json()
        assert hit_body["refused"] is False
        assert hit_body["citations"][0]["file"] == "online_vpn.md"

        # 3. 传入空列表清空索引（全部下线场景）
        resp_empty = client.post("/api/kb/reindex", json={"file_paths": []})
        assert resp_empty.status_code == 200
        assert resp_empty.json()["files_count"] == 0
        assert resp_empty.json()["chunks_count"] == 0

        qa_empty = client.post("/api/qa", json={"question": "VPN 连不上"})
        assert qa_empty.status_code == 200
        assert qa_empty.json()["refused"] is True
        assert qa_empty.json()["reason"] == "empty_index"


def test_reindex_rejects_path_traversal(tmp_path: Path) -> None:
    kb_dir = tmp_path / "kb"
    kb_dir.mkdir()
    app = create_app(
        embedder=FakeEmbedder(),
        llm_client=SpyLLM("ok [1]"),
        docs_dir=kb_dir,
        persist_dir=tmp_path / "chroma",
    )
    with TestClient(app) as client:
        resp = client.post("/api/kb/reindex", json={"file_paths": ["../../etc/passwd"]})
        assert resp.status_code == 400


def test_qa_threshold_refusal_skips_llm() -> None:
    llm = SpyLLM("不应该被调用 [1]")
    retriever = FakeRetriever([
        {"text": "无关内容", "metadata": {"file": "a.md", "heading": "H1"}, "similarity": 0.21}
    ])
    app = create_app(retriever=retriever, llm_client=llm, similarity_threshold=0.35)
    with TestClient(app) as client:
        resp = client.post("/api/qa", json={"question": "今天食堂吃什么"})
    assert resp.status_code == 200
    body = resp.json()
    assert body["refused"] is True
    assert body["reason"] == "low_similarity"
    assert body["citations"] == []
    assert llm.calls == 0


def test_qa_model_refusal_and_missing_citation_guard() -> None:
    hits = [{"text": "VPN 排查步骤", "metadata": {"file": "vpn.md", "heading": "步骤"}, "similarity": 0.72}]

    # 生成侧无依据拒答
    llm_refuse = SpyLLM(REFUSAL_ANSWER)
    app1 = create_app(retriever=FakeRetriever(hits), llm_client=llm_refuse)
    with TestClient(app1) as client1:
        r1 = client1.post("/api/qa", json={"question": "MacBook 碎屏保修政策是什么"}).json()
    assert r1["refused"] is True
    assert r1["reason"] == "model_refusal"
    assert r1["citations"] == []

    # 生成结果未带引用编号时也触发防幻觉拒答
    llm_no_cite = SpyLLM("请重启电脑试试。")
    app2 = create_app(retriever=FakeRetriever(hits), llm_client=llm_no_cite)
    with TestClient(app2) as client2:
        r2 = client2.post("/api/qa", json={"question": "VPN 连不上"}).json()
    assert r2["refused"] is True
    assert r2["reason"] == "missing_valid_citations"

