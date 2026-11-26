"""相似工单推荐模块：Chroma 集合 smartdesk_tickets 的幂等索引与余弦相似检索（不调用生成模型）。"""

from __future__ import annotations

from pathlib import Path
from typing import Any

from pydantic import BaseModel, Field

from app.ingest import Embedder, _CHROMA_LOCK, get_chroma_client

TICKETS_COLLECTION_NAME = "smartdesk_tickets"


class TicketIndexRequest(BaseModel):
    """单条工单向量索引请求体。"""

    ticket_id: int = Field(..., ge=1, description="工单 ID")
    title: str = Field(..., min_length=1, description="工单标题")
    description: str = Field(..., min_length=1, description="工单描述")
    status: str | None = None
    category: str | None = None


class TicketIndexResponse(BaseModel):
    """工单索引响应体。"""

    status: str
    ticket_id: int
    collection: str
    count: int


class TicketSimilarRequest(BaseModel):
    """相似工单检索请求体（支持传 ticket_id 或标题+描述）。"""

    ticket_id: int | None = Field(default=None, ge=1)
    title: str | None = None
    description: str | None = None
    top_k: int = Field(default=5, ge=1, le=20)


class SimilarTicketHit(BaseModel):
    """单条相似工单命中项。"""

    ticket_id: int
    similarity: float


class TicketSimilarResponse(BaseModel):
    """相似工单检索响应体。"""

    items: list[SimilarTicketHit]


def _build_ticket_text(title: str, description: str) -> str:
    return f"{title.strip()}\n{description.strip()}".strip()


def index_ticket_to_chroma(
    ticket_id: int,
    title: str,
    description: str,
    persist_dir: str | Path,
    embedder: Embedder,
    collection_name: str = TICKETS_COLLECTION_NAME,
    status: str | None = None,
    category: str | None = None,
) -> int:
    """将单条工单写入 smartdesk_tickets 集合；重复索引同一 ticket_id 时幂等覆盖。"""
    doc_text = _build_ticket_text(title, description)
    vector = embedder.embed_documents([doc_text])[0]
    meta: dict[str, Any] = {"ticket_id": ticket_id}
    if status:
        meta["status"] = status
    if category:
        meta["category"] = category

    client = get_chroma_client(persist_dir)
    with _CHROMA_LOCK:
        collection = client.get_or_create_collection(
            name=collection_name,
            metadata={"hnsw:space": "cosine"},
        )
        # 使用 upsert + 固定文档 id=str(ticket_id)，保证幂等覆盖不重复
        collection.upsert(
            ids=[str(ticket_id)],
            documents=[doc_text],
            metadatas=[meta],
            embeddings=[vector],
        )
        return int(collection.count())


def query_similar_tickets(
    persist_dir: str | Path,
    embedder: Embedder,
    ticket_id: int | None = None,
    title: str | None = None,
    description: str | None = None,
    top_k: int = 5,
    collection_name: str = TICKETS_COLLECTION_NAME,
) -> list[SimilarTicketHit]:
    """检索相似工单并排除自身；空集合或集合不存在时返回空列表。"""
    persist_path = Path(persist_dir)
    if not persist_path.exists():
        return []

    client = get_chroma_client(persist_path)
    with _CHROMA_LOCK:
        existing_names = {c.name for c in client.list_collections()}
        if collection_name not in existing_names:
            return []

        collection = client.get_collection(name=collection_name)
        total = int(collection.count())
        if total == 0:
            return []

        query_text = _build_ticket_text(title or "", description or "")
        if not query_text:
            if ticket_id is None:
                return []
            existing = collection.get(ids=[str(ticket_id)], include=["documents"])
            docs = existing.get("documents") or []
            if not docs or not docs[0]:
                return []
            query_text = str(docs[0]).strip()

        query_vec = embedder.embed_query(query_text)
        # 若需排除自身，多取 1 条再过滤
        fetch_n = min(total, top_k + (1 if ticket_id is not None else 0))
        raw = collection.query(
            query_embeddings=[query_vec],
            n_results=fetch_n,
            include=["metadatas", "distances"],
        )

    ids_list = (raw.get("ids") or [[]])[0]
    metas = (raw.get("metadatas") or [[]])[0]
    dists = (raw.get("distances") or [[]])[0]

    hits: list[SimilarTicketHit] = []
    self_id_str = str(ticket_id) if ticket_id is not None else None
    for doc_id, meta, dist in zip(ids_list, metas, dists):
        if self_id_str is not None and str(doc_id) == self_id_str:
            continue
        tid = int((meta or {}).get("ticket_id") or doc_id)
        similarity = round(max(-1.0, min(1.0, 1.0 - float(dist))), 6)
        hits.append(SimilarTicketHit(ticket_id=tid, similarity=similarity))
        if len(hits) >= top_k:
            break

    return hits
