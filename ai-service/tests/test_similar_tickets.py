"""模块 8 相似工单离线单元测试：幂等索引、查询排除自身、空集合安全返回空列表。"""

from __future__ import annotations

import math
from pathlib import Path

from fastapi.testclient import TestClient

from app.ingest import get_chroma_client
from app.main import create_app
from app.ticket_similarity import TICKETS_COLLECTION_NAME


class DeterministicTicketEmbedder:
    """确定性关键词向量器，0 真实网关/模型下载依赖。"""

    def _vec(self, text: str) -> list[float]:
        low = text.lower()
        dims = [
            float("vpn" in low or "401" in low or "403" in low),
            float("wifi" in low or "802.1x" in low),
            float("ad" in low or "锁定" in text or "密码" in text),
            0.05,
        ]
        norm = math.sqrt(sum(v * v for v in dims)) or 1.0
        return [v / norm for v in dims]

    def embed_documents(self, texts: list[str]) -> list[list[float]]:
        return [self._vec(t) for t in texts]

    def embed_query(self, query: str) -> list[float]:
        return self._vec(query)


def test_similar_empty_collection_returns_empty_list(tmp_path: Path) -> None:
    app = create_app(
        embedder=DeterministicTicketEmbedder(),
        persist_dir=tmp_path / "chroma_empty",
    )
    with TestClient(app) as client:
        r1 = client.post("/api/tickets/similar", json={"title": "VPN 报错", "description": "401"})
        assert r1.status_code == 200
        assert r1.json() == {"items": []}

        r2 = client.post("/api/tickets/similar", json={"ticket_id": 999})
        assert r2.status_code == 200
        assert r2.json() == {"items": []}


def test_index_idempotent_and_similar_excludes_self(tmp_path: Path) -> None:
    app = create_app(
        embedder=DeterministicTicketEmbedder(),
        persist_dir=tmp_path / "chroma_tickets",
    )
    with TestClient(app) as client:
        # 索引 3 条工单
        assert client.post(
            "/api/tickets/index",
            json={"ticket_id": 101, "title": "SSL VPN 报错 401", "description": "远程拨号认证失败"},
        ).json()["count"] == 1
        assert client.post(
            "/api/tickets/index",
            json={"ticket_id": 102, "title": "SSL VPN 提示 403", "description": "合规检查未通过"},
        ).json()["count"] == 2
        assert client.post(
            "/api/tickets/index",
            json={"ticket_id": 103, "title": "Wi-Fi 802.1X 失败", "description": "无线证书过期"},
        ).json()["count"] == 3

        # 重复索引 101，集合总数保持为 3（幂等覆盖，不重复）
        dup = client.post(
            "/api/tickets/index",
            json={"ticket_id": 101, "title": "SSL VPN 报错 401（更新）", "description": "远程拨号认证失败"},
        )
        assert dup.status_code == 200
        assert dup.json()["count"] == 3

        # 直接核对 Chroma 集合内文档 ID 唯一且内容已覆盖
        col = get_chroma_client(tmp_path / "chroma_tickets").get_collection(TICKETS_COLLECTION_NAME)
        stored = col.get(include=["documents"])
        assert sorted(stored["ids"]) == ["101", "102", "103"]
        doc_101 = stored["documents"][stored["ids"].index("101")]
        assert "SSL VPN 报错 401（更新）" in doc_101

        # 按 ticket_id=101 查询相似，排除自身且 102 排第一
        sim = client.post(
            "/api/tickets/similar",
            json={"ticket_id": 101, "top_k": 5},
        )
        assert sim.status_code == 200
        items = sim.json()["items"]
        returned_ids = [x["ticket_id"] for x in items]
        assert 101 not in returned_ids
        assert returned_ids[0] == 102
        assert items[0]["similarity"] > items[1]["similarity"]

        # 按工单文本（不传 ticket_id）查询相似，VPN 工单 101/102 排在 Wi-Fi 工单 103 前面
        text_sim = client.post(
            "/api/tickets/similar",
            json={"title": "VPN 拨号报错 401", "description": "无法连上网关", "top_k": 3},
        )
        assert text_sim.status_code == 200
        text_ids = [x["ticket_id"] for x in text_sim.json()["items"]]
        assert set(text_ids[:2]) == {101, 102}
        assert text_ids[2] == 103

        # 空白标题或描述应被 422 拦截
        blank_resp = client.post(
            "/api/tickets/index",
            json={"ticket_id": 104, "title": "   ", "description": "内容"},
        )
        assert blank_resp.status_code == 422
