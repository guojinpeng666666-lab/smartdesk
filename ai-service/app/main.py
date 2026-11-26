"""SmartDesk Python AI 服务入口（模块 4：知识库索引重建与 RAG 问答）。"""

from __future__ import annotations

import os
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any

import httpx
from fastapi import Body, FastAPI, HTTPException

from app.ingest import (
    DEFAULT_BGE_QUERY_INSTRUCTION,
    DEFAULT_CONFIG_PATH,
    Embedder,
    LocalBgeEmbedder,
    load_config,
    reindex_to_chroma,
)
from app.qa_service import (
    REFUSAL_ANSWER,
    SYSTEM_PROMPT,
    ChromaRetriever,
    LLMGenerator,
    MagpieLLMClient,
    QaRequest,
    QaResponse,
    ReindexRequest,
    ReindexResponse,
    Retriever,
    build_rag_prompt,
    extract_cited_indices,
    is_model_refusal,
)
from app.triage_service import (
    MagpieChatClient,
    TriageChatClient,
    TriageEngine,
    TriageRequest,
    TriageResponse,
    TriageServiceError,
)
from app.ticket_similarity import (
    TICKETS_COLLECTION_NAME,
    TicketIndexRequest,
    TicketIndexResponse,
    TicketSimilarRequest,
    TicketSimilarResponse,
    index_ticket_to_chroma,
    query_similar_tickets,
)
from app.draft_service import (
    DraftRequest,
    DraftResponse,
    generate_ticket_draft,
)

BASE_DIR = Path(__file__).resolve().parent.parent


def create_app(
    config_path: str | Path | None = None,
    retriever: Retriever | None = None,
    llm_client: LLMGenerator | None = None,
    triage_client: TriageChatClient | None = None,
    embedder: Embedder | None = None,
    similarity_threshold: float | None = None,
    top_k: int | None = None,
    docs_dir: str | Path | None = None,
    persist_dir: str | Path | None = None,
) -> FastAPI:
    """创建 FastAPI 应用实例，支持注入依赖以便离线单元测试。"""
    cfg = load_config(config_path or DEFAULT_CONFIG_PATH)
    emb_cfg = cfg.get("embedding", {})
    llm_cfg = cfg.get("llm", {})
    chroma_cfg = cfg.get("chroma", {})
    kb_cfg = cfg.get("kb", {})
    chunk_cfg = cfg.get("chunk", {})
    ret_cfg = cfg.get("retrieval", {})

    resolved_docs_dir = Path(
        docs_dir
        or os.environ.get("KB_DIR")
        or (BASE_DIR / kb_cfg.get("docs_dir", "../docs/kb"))
    ).resolve()
    resolved_persist_dir = Path(
        persist_dir
        or os.environ.get("CHROMA_PERSIST_DIR")
        or (BASE_DIR / chroma_cfg.get("persist_dir", "chroma_db"))
    ).resolve()
    collection_name = str(chroma_cfg.get("collection_name", "smartdesk_kb"))
    active_top_k = top_k if top_k is not None else int(ret_cfg.get("top_k", 4))
    active_threshold = (
        similarity_threshold
        if similarity_threshold is not None
        else float(ret_cfg.get("similarity_threshold", 0.35))
    )

    @asynccontextmanager
    async def lifespan(application: FastAPI):
        if application.state.embedder is None and application.state.retriever is None:
            application.state.embedder = LocalBgeEmbedder(
                model_name=os.environ.get(
                    "EMBEDDING_MODEL",
                    emb_cfg.get("model", "BAAI/bge-small-zh-v1.5"),
                ),
                query_instruction=emb_cfg.get(
                    "query_instruction", DEFAULT_BGE_QUERY_INSTRUCTION
                ),
                normalize=bool(emb_cfg.get("normalize", True)),
            )
        if application.state.retriever is None:
            application.state.retriever = ChromaRetriever(
                persist_dir=resolved_persist_dir,
                collection_name=collection_name,
                embedder=application.state.embedder,
            )
        if application.state.llm_client is None:
            application.state.llm_client = MagpieLLMClient(
                base_url=os.environ.get(
                    "AI_GATEWAY_BASE_URL",
                    llm_cfg.get("base_url", "http://127.0.0.1:3425/v1"),
                ),
                model=os.environ.get(
                    "AI_CHAT_MODEL",
                    llm_cfg.get("model", "amd-tokenlab/DeepSeek-V4-Flash"),
                ),
                api_key_env=llm_cfg.get("api_key_env", "AI_GATEWAY_API_KEY"),
                fallback_api_key_env=llm_cfg.get("fallback_api_key_env", "MAGPIE_API_KEY"),
                timeout_seconds=float(llm_cfg.get("timeout_seconds", 120)),
                max_tokens=int(llm_cfg.get("max_tokens", 1024)),
            )
        if application.state.triage_client is None:
            application.state.triage_client = MagpieChatClient(
                base_url=os.environ.get(
                    "AI_GATEWAY_BASE_URL",
                    llm_cfg.get("base_url", "http://127.0.0.1:3425/v1"),
                ),
                model=os.environ.get(
                    "AI_CHAT_MODEL",
                    llm_cfg.get("model", "amd-tokenlab/DeepSeek-V4-Flash"),
                ),
                api_key_env=llm_cfg.get("api_key_env", "AI_GATEWAY_API_KEY"),
                fallback_api_key_env=llm_cfg.get("fallback_api_key_env", "MAGPIE_API_KEY"),
                timeout_seconds=float(llm_cfg.get("timeout_seconds", 120)),
                max_tokens=512,
            )
        yield

    application = FastAPI(title="SmartDesk AI Service", version="0.3.0", lifespan=lifespan)
    application.state.embedder = embedder
    application.state.retriever = retriever
    application.state.llm_client = llm_client
    application.state.triage_client = triage_client
    application.state.docs_dir = resolved_docs_dir
    application.state.persist_dir = resolved_persist_dir
    application.state.collection_name = collection_name
    application.state.top_k = active_top_k
    application.state.similarity_threshold = active_threshold
    application.state.chunk_cfg = {
        "target_min": int(chunk_cfg.get("target_min", 400)),
        "target_max": int(chunk_cfg.get("target_max", 600)),
        "overlap": int(chunk_cfg.get("overlap", 50)),
    }

    @application.get("/health")
    def health() -> dict[str, str]:
        """健康检查接口。"""
        return {"status": "ok", "service": "smartdesk-ai-service"}

    @application.post("/api/kb/reindex", response_model=ReindexResponse)
    def reindex(req: ReindexRequest | None = Body(default=None)) -> ReindexResponse:
        """重建知识库 Chroma 索引（传入 file_paths 时仅索引上线清单）。"""
        file_paths = req.file_paths if req is not None else None
        try:
            result: dict[str, Any] = reindex_to_chroma(
                docs_dir=application.state.docs_dir,
                persist_dir=application.state.persist_dir,
                collection_name=application.state.collection_name,
                file_paths=file_paths,
                embedder=application.state.embedder,
                target_min=application.state.chunk_cfg["target_min"],
                target_max=application.state.chunk_cfg["target_max"],
                overlap=application.state.chunk_cfg["overlap"],
            )
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc
        except FileNotFoundError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

        return ReindexResponse(
            status="ok",
            files_count=result["files_count"],
            chunks_count=result["chunks_count"],
            collection=application.state.collection_name,
            files=result["files"],
        )

    @application.post("/api/qa", response_model=QaResponse)
    def qa(req: QaRequest) -> QaResponse:
        """RAG 知识问答接口（阈值拒答 + 生成侧拒答 + 引用标注）。"""
        question = req.question.strip()
        if not question:
            raise HTTPException(status_code=422, detail="question 不能为空")

        active_retriever: Retriever = application.state.retriever
        active_llm: LLMGenerator = application.state.llm_client
        model_name = getattr(active_llm, "model", "amd-tokenlab/DeepSeek-V4-Flash")

        hits = active_retriever.retrieve(
            question=question,
            top_k=application.state.top_k,
        )
        if not hits:
            return QaResponse(
                answer="知识库暂无可用文档，请先重建索引",
                citations=[],
                refused=True,
                reason="empty_index",
                model=model_name,
                max_similarity=0.0,
            )

        max_similarity = max(float(h.get("similarity", 0.0)) for h in hits)
        if max_similarity < application.state.similarity_threshold:
            # 防幻觉第一重：最高相似度低于 0.35 直接拒答，不调用生成模型
            return QaResponse(
                answer=REFUSAL_ANSWER,
                citations=[],
                refused=True,
                reason="low_similarity",
                model=model_name,
                max_similarity=round(max_similarity, 6),
            )

        user_prompt, all_citations = build_rag_prompt(question=question, hits=hits)
        try:
            answer = active_llm.generate(
                system_prompt=SYSTEM_PROMPT,
                user_prompt=user_prompt,
            )
        except httpx.HTTPError as exc:
            raise HTTPException(status_code=502, detail=f"调用模型网关失败: {exc}") from exc

        # 防幻觉第二重：模型侧判定参考资料不足以作答时拒答
        if is_model_refusal(answer):
            return QaResponse(
                answer=REFUSAL_ANSWER,
                citations=[],
                refused=True,
                reason="model_refusal",
                model=model_name,
                max_similarity=round(max_similarity, 6),
            )

        # 防幻觉第三重：强制答案带引用编号（若模型漏标则视为未按规范引用并拒答，避免无来源输出）
        cited_indices = extract_cited_indices(answer)
        valid_indices = {c.index for c in all_citations}
        matched_citations = [c for c in all_citations if c.index in set(cited_indices)]
        if not cited_indices or not set(cited_indices).issubset(valid_indices) or not matched_citations:
            return QaResponse(
                answer=REFUSAL_ANSWER,
                citations=[],
                refused=True,
                reason="missing_valid_citations",
                model=model_name,
                max_similarity=round(max_similarity, 6),
            )

        return QaResponse(
            answer=answer,
            citations=all_citations,
            refused=False,
            reason=None,
            model=model_name,
            max_similarity=round(max_similarity, 6),
        )

    @application.post("/api/triage", response_model=TriageResponse)
    def triage(req: TriageRequest) -> TriageResponse:
        """工单智能分诊接口（结构化 JSON + 校验链 + 最多 1 次自纠）。"""
        title = req.title.strip()
        description = req.description.strip()
        if not title or not description:
            raise HTTPException(status_code=422, detail="title 和 description 不能为空")

        engine = TriageEngine(
            chat_client=application.state.triage_client,
            network_max_retries=1,
            validation_max_retries=1,
        )
        try:
            result = engine.run(title=title, description=description)
            return result.response
        except TriageServiceError as exc:
            raise HTTPException(status_code=exc.status_code, detail=str(exc)) from exc

    @application.post("/api/tickets/index", response_model=TicketIndexResponse)
    def index_ticket(req: TicketIndexRequest) -> TicketIndexResponse:
        """将工单标题+描述向量化写入 Chroma 集合 smartdesk_tickets（幂等覆盖）。"""
        title = req.title.strip()
        description = req.description.strip()
        if not title or not description:
            raise HTTPException(status_code=422, detail="title 和 description 不能为空")

        count = index_ticket_to_chroma(
            ticket_id=req.ticket_id,
            title=title,
            description=description,
            persist_dir=application.state.persist_dir,
            embedder=application.state.embedder,
            collection_name=TICKETS_COLLECTION_NAME,
            status=req.status,
            category=req.category,
        )
        return TicketIndexResponse(
            status="ok",
            ticket_id=req.ticket_id,
            collection=TICKETS_COLLECTION_NAME,
            count=count,
        )

    @application.post("/api/tickets/similar", response_model=TicketSimilarResponse)
    def similar_tickets(req: TicketSimilarRequest) -> TicketSimilarResponse:
        """检索相似工单（支持按工单 id 或文本查询，排除自身，空集合返回空列表）。"""
        has_text = bool((req.title or "").strip() or (req.description or "").strip())
        if req.ticket_id is None and not has_text:
            raise HTTPException(status_code=422, detail="ticket_id 与工单文本不能同时为空")

        items = query_similar_tickets(
            persist_dir=application.state.persist_dir,
            embedder=application.state.embedder,
            ticket_id=req.ticket_id,
            title=req.title,
            description=req.description,
            top_k=req.top_k,
            collection_name=TICKETS_COLLECTION_NAME,
        )
        return TicketSimilarResponse(items=items)

    @application.post("/api/draft", response_model=DraftResponse)
    def draft_reply(req: DraftRequest) -> DraftResponse:
        """工单回复草稿生成接口（基于知识库检索，无依据时生成致歉+补充信息清单草稿）。"""
        title = req.title.strip()
        description = req.description.strip()
        if not title or not description:
            raise HTTPException(status_code=422, detail="title 和 description 不能为空")

        try:
            return generate_ticket_draft(
                title=title,
                description=description,
                retriever=application.state.retriever,
                llm_client=application.state.llm_client,
                top_k=application.state.top_k,
                similarity_threshold=application.state.similarity_threshold,
            )
        except httpx.HTTPError as exc:
            raise HTTPException(status_code=502, detail=f"调用模型网关失败: {exc}") from exc
        except RuntimeError as exc:
            raise HTTPException(status_code=502, detail=f"模型网关返回异常: {exc}") from exc

    return application


# 延迟到 uvicorn 启动（import app.main:app）时创建应用；测试通过 create_app 注入 mock
app = create_app()
