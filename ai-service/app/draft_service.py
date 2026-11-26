"""工单回复草稿生成核心模块：知识库检索 + 有依据草稿（带引用）/ 无依据补充信息型草稿。"""

from __future__ import annotations

from typing import Any

from pydantic import BaseModel, Field

from app.qa_service import (
    CitationItem,
    LLMGenerator,
    Retriever,
    build_rag_prompt,
    extract_cited_indices,
)

INSUFFICIENT_GROUNDING_MARKER = "INSUFFICIENT_GROUNDING"

DRAFT_GROUNDED_SYSTEM_PROMPT = (
    "你是企业 IT 服务台（Service Desk）支持工程师。请基于下方「参考资料」为员工工单撰写一份可直接发送的中文回复草稿。\n"
    "请严格遵守以下规则：\n"
    "1. 语气专业、礼貌、简洁，先简要说明排查结论，再按编号列出清晰可执行的处理步骤。\n"
    "2. 所有排查步骤、命令、配置与判断标准必须严格来源于「参考资料」，严禁编造或推测资料之外的内容。\n"
    "3. 必须在对应步骤或句末使用资料编号标注引用，例如 [1] 或 [1][2]。\n"
    "4. 如果「参考资料」与工单问题无关或不足以给出可靠处理步骤，不要强行编造步骤，请仅原样回复："
    f"{INSUFFICIENT_GROUNDING_MARKER}"
)

DRAFT_NO_GROUNDING_SYSTEM_PROMPT = (
    "你是企业 IT 服务台（Service Desk）支持工程师。当前企业 IT 知识库中没有匹配该工单的标准处理方案。\n"
    "请为员工撰写一份中文回复草稿，严格遵守以下规则：\n"
    "1. 必须包含两个部分：\n"
    "   - 礼貌致歉：说明已收到工单，但当前暂无可直接定位该问题的标准操作依据，暂无法立即给出处理步骤；\n"
    "   - 需要补充的信息清单：结合工单标题与描述，用编号列出 3~5 项需要员工补充确认的关键信息（例如报错截图、错误代码、发生时间、影响范围、账号/设备或网络环境等）。\n"
    "2. 严禁编造任何排查步骤、命令、参数、修复方法或业务承诺。\n"
    "3. 语气专业简洁，不要输出引用编号（如 [1]）。"
)

FALLBACK_NO_GROUNDING_DRAFT = (
    "您好，非常抱歉给您的工作带来不便。我们已收到您反馈的问题，但当前知识库中暂未检索到可直接对应的标准处理方案，"
    "为避免误导，暂不提供未经验证的处理步骤。\n\n"
    "为便于支持工程师尽快为您定位并推进解决，请补充以下信息：\n"
    "1. 问题首次发生的时间、频率及影响范围（仅本人设备还是多人受影响）；\n"
    "2. 完整的错误提示文字或页面/客户端报错截图；\n"
    "3. 当前使用的账号、设备类型/操作系统及网络环境（办公内网、Wi-Fi 或远程接入）。\n\n"
    "收到补充信息后我们将第一时间为您进一步核查处理。"
)


class DraftRequest(BaseModel):
    """回复草稿生成请求体。"""

    title: str = Field(..., min_length=1, max_length=200, description="工单标题")
    description: str = Field(..., min_length=1, description="工单详细描述")


class DraftResponse(BaseModel):
    """回复草稿生成响应体（包含 {draft, citations[], refused_grounding}）。"""

    draft: str
    citations: list[CitationItem]
    refused_grounding: bool
    model: str | None = None


def _build_no_grounding_user_prompt(title: str, description: str) -> str:
    return (
        f"工单标题：{title}\n"
        f"工单描述：{description}\n\n"
        "请生成「致歉 + 需要补充的信息清单」型回复草稿，不要编造处理步骤。"
    )


def generate_ticket_draft(
    title: str,
    description: str,
    retriever: Retriever,
    llm_client: LLMGenerator,
    top_k: int = 4,
    similarity_threshold: float = 0.35,
) -> DraftResponse:
    """检索知识库并生成工单回复草稿；无依据时走补充信息清单分支并置 refused_grounding=True。"""
    clean_title = title.strip()
    clean_desc = description.strip()
    query_text = f"{clean_title}\n{clean_desc}".strip()
    model_name = getattr(llm_client, "model", "amd-tokenlab/DeepSeek-V4-Flash")

    hits: list[dict[str, Any]] = retriever.retrieve(question=query_text, top_k=top_k)
    max_similarity = max((float(h.get("similarity", 0.0)) for h in hits), default=0.0)

    if not hits or max_similarity < similarity_threshold:
        # 无知识库依据：生成「致歉 + 需要补充的信息清单」型草稿，不编造处理步骤
        no_grounding_prompt = _build_no_grounding_user_prompt(clean_title, clean_desc)
        draft_text = llm_client.generate(
            system_prompt=DRAFT_NO_GROUNDING_SYSTEM_PROMPT,
            user_prompt=no_grounding_prompt,
        ).strip()
        if not draft_text:
            draft_text = FALLBACK_NO_GROUNDING_DRAFT
        return DraftResponse(
            draft=draft_text,
            citations=[],
            refused_grounding=True,
            model=model_name,
        )

    # 有命中片段：基于参考资料生成带引用编号的回复草稿
    context_prompt, all_citations = build_rag_prompt(
        question=f"工单标题：{clean_title}\n工单描述：{clean_desc}",
        hits=hits,
    )
    grounded_user_prompt = (
        f"{context_prompt}\n"
        "请生成发给员工的回复草稿（语气专业简洁、给出处理步骤，并在步骤中标注 [1] 等引用编号）。"
    )
    draft_text = llm_client.generate(
        system_prompt=DRAFT_GROUNDED_SYSTEM_PROMPT,
        user_prompt=grounded_user_prompt,
    ).strip()

    # 若模型判定资料不足，或未按规范带入有效引用编号，则兜底回退到补充信息型草稿
    cited_indices = extract_cited_indices(draft_text)
    valid_indices = {c.index for c in all_citations}
    if (
        not draft_text
        or INSUFFICIENT_GROUNDING_MARKER in draft_text
        or not cited_indices
        or not set(cited_indices).issubset(valid_indices)
    ):
        return DraftResponse(
            draft=FALLBACK_NO_GROUNDING_DRAFT,
            citations=[],
            refused_grounding=True,
            model=model_name,
        )

    return DraftResponse(
        draft=draft_text,
        citations=all_citations,
        refused_grounding=False,
        model=model_name,
    )
