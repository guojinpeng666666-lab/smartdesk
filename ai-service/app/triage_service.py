"""工单智能分诊核心模块：结构化 JSON 输出 + 校验链 + 独立双预算重试。"""

from __future__ import annotations

import json
import os
import time
from dataclasses import dataclass
from typing import Any, Literal, Protocol

import httpx
from pydantic import BaseModel, Field, ValidationError, field_validator

ALLOWED_CATEGORIES: tuple[str, ...] = (
    "VPN",
    "NETWORK",
    "ACCOUNT",
    "SOFTWARE",
    "HARDWARE",
    "OTHER",
)
ALLOWED_PRIORITIES: tuple[str, ...] = ("LOW", "MEDIUM", "HIGH", "URGENT")
ALLOWED_ASSIGNEE_ROLES: tuple[str, ...] = ("L1", "L2")

TRIAGE_SYSTEM_PROMPT = (
    "你是企业 IT 服务台（Service Desk）智能分诊专家。请分析工单的根本原因，严格只输出一个纯 JSON 对象，禁止输出 Markdown 代码块（如 ```json）或任何额外说明文本。\n\n"
    "输出 Schema：\n"
    '{"category":"<分类>","priority":"<优先级>","assignee_role":"<L1或L2>","summary":"<一句话摘要>","reason":"<判断依据>"}\n\n'
    "1. category 必须严格为以下六个英文枚举之一（禁止自创或输出中文）：\n"
    "- VPN：SSL VPN 客户端拨号失败、虚拟网卡异常、分流路由故障、VPN 网关连通问题。\n"
    "- NETWORK：办公室有线/无线 Wi-Fi 断网、802.1X 认证失败、DNS 解析异常、VLAN/出口网络故障（即使表现为系统打不开，只要根因是网络/DNS 即归此类）。\n"
    "- ACCOUNT：域账号锁定、密码重置、MFA 动态令牌、共享文件夹或业务系统 403 无权限/权限申请。\n"
    "- SOFTWARE：Office/Outlook/IDEA/浏览器/业务软件崩溃、激活失败、OST 同步报错或软件兼容性故障。\n"
    "- HARDWARE：笔记本电脑、显示器、键盘鼠标、打印机等 IT 硬件设备或外设故障。\n"
    "- OTHER：工位座椅/饮水机/照明等行政物业报修、非 IT 咨询等事务。\n"
    "硬规则：行政/物业/非 IT 事务（家具、饮水机、保洁、快递等）必须填 OTHER，禁止填 SOFTWARE/HARDWARE。\n\n"
    "2. priority 必须严格为以下四个枚举之一：\n"
    "- URGENT：全员/区域/网关集群大面积瘫痪、安全应急或 P1 故障。\n"
    "- HIGH：影响多人或核心业务系统（OA、报销、邮箱）不可用，或单人完全无法办公（如电脑蓝屏无法开机、域账号锁定无法登录、有线/VPN 完全无法工作）。\n"
    "- MEDIUM：单人单设备局部故障（最高 MEDIUM，除非完全无法办公），如单一软件报错但有替代方案、会议室或办公区 Wi-Fi 偶发掉线且可插网线绕过、单一模块 403 缺权限。\n"
    "- LOW：常规权限新增申请、行政物业报修、咨询或低紧急性事务。\n"
    "优先级升级规则：影响多人，或核心业务系统（OA、报销、邮箱）不可用且无可用替代方式时，优先级不低于 HIGH；存在可用替代方式（如网页版可正常使用）或单人单设备故障时，最高 MEDIUM，除非完全无法办公。\n\n"
    "3. assignee_role 必须严格为 L1 或 L2：\n"
    "- L1：常见账号解锁/权限申请、常规软件报错、外设/行政分流或一线标准 SOP 处理。\n"
    "- L2：VPN 网关/集群、VLAN/802.1X/DNS 等网络底层故障、硬件主板/蓝屏深度排障。\n\n"
    "4. summary：一句话概括核心问题（不超过 60 字）。\n"
    "5. reason：简要说明分类、优先级与处理层级判断依据。\n\n"
    "OTHER 示例：\n"
    "输入：工单标题：二楼茶水间微波炉故障及工位挡板松动 / 工单描述：请安排行政物业人员检修茶水间微波炉并加固工位挡板。\n"
    '输出：{"category":"OTHER","priority":"LOW","assignee_role":"L1","summary":"二楼茶水间微波炉故障及工位挡板松动需物业检修","reason":"属于行政物业设施报修，非IT软硬件故障，category必须为OTHER，优先级LOW，由L1转交行政物业。"}'
)


class TriageRequest(BaseModel):
    """智能分诊请求体。"""

    title: str = Field(..., min_length=1, max_length=200, description="工单标题")
    description: str = Field(..., min_length=1, description="工单详细描述")


class TriageResponse(BaseModel):
    """智能分诊响应体（严格对应模块 6 契约）。"""

    category: Literal["VPN", "NETWORK", "ACCOUNT", "SOFTWARE", "HARDWARE", "OTHER"]
    priority: Literal["LOW", "MEDIUM", "HIGH", "URGENT"]
    assignee_role: Literal["L1", "L2"]
    summary: str = Field(..., min_length=1)
    reason: str = Field(..., min_length=1)

    @field_validator("summary", "reason")
    @classmethod
    def _not_blank(cls, value: str) -> str:
        stripped = value.strip()
        if not stripped:
            raise ValueError("字段不能为空白字符串")
        return stripped


class TriageChatClient(Protocol):
    """多轮对话客户端协议，便于在离线测试中注入 mock。"""

    model: str

    def chat(self, messages: list[dict[str, str]]) -> str:
        ...


class MagpieChatClient:
    """调用本地 Magpie OpenAI 兼容网关的多轮对话客户端。"""

    def __init__(
        self,
        base_url: str,
        model: str = "amd-tokenlab/DeepSeek-V4-Flash",
        api_key_env: str = "AI_GATEWAY_API_KEY",
        fallback_api_key_env: str = "MAGPIE_API_KEY",
        timeout_seconds: float = 120.0,
        max_tokens: int = 512,
    ) -> None:
        self.base_url = base_url.rstrip("/")
        self.model = model
        self.api_key_env = api_key_env
        self.fallback_api_key_env = fallback_api_key_env
        self.timeout_seconds = timeout_seconds
        self.max_tokens = max_tokens

    def chat(self, messages: list[dict[str, str]]) -> str:
        headers: dict[str, str] = {"Content-Type": "application/json"}
        api_key = (
            os.environ.get(self.api_key_env, "").strip()
            or os.environ.get(self.fallback_api_key_env, "").strip()
        )
        if api_key:
            headers["Authorization"] = f"Bearer {api_key}"

        payload = {
            "model": self.model,
            "messages": messages,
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


@dataclass
class ValidationChainResult:
    """分诊输出校验链单次结果。"""

    passed: bool
    failed_step: str | None = None
    reason: str | None = None
    output: TriageResponse | None = None


def validate_triage_output(raw_text: str) -> ValidationChainResult:
    """按校验链依次校验模型输出：JSON 可解析 -> 枚举合法 -> 字段齐全。"""
    text = (raw_text or "").strip()
    if not text:
        return ValidationChainResult(
            passed=False,
            failed_step="json_parse",
            reason="模型输出为空，请仅输出一个合法 JSON 对象",
        )

    # 1. JSON 可解析
    try:
        payload = json.loads(text)
    except json.JSONDecodeError as exc:
        return ValidationChainResult(
            passed=False,
            failed_step="json_parse",
            reason=f"JSON 解析失败（{exc.msg}），请只输出纯 JSON，不要带 Markdown 代码块或前后缀",
        )

    if not isinstance(payload, dict):
        return ValidationChainResult(
            passed=False,
            failed_step="json_parse",
            reason="顶层必须是 JSON 对象（dict）",
        )

    # 2. 字段齐全性检查
    required_keys = ("category", "priority", "assignee_role", "summary", "reason")
    missing = [k for k in required_keys if k not in payload or payload[k] is None or not str(payload[k]).strip()]
    if missing:
        return ValidationChainResult(
            passed=False,
            failed_step="required_fields",
            reason=f"缺少或为空的必填字段: {', '.join(missing)}",
        )

    # 3. 枚举合法性检查（category / priority / assignee_role）
    cat = str(payload.get("category")).strip()
    pri = str(payload.get("priority")).strip()
    role = str(payload.get("assignee_role")).strip()
    enum_errors: list[str] = []
    if cat not in ALLOWED_CATEGORIES:
        enum_errors.append(f"category='{cat}' 非法，必须为 {'/'.join(ALLOWED_CATEGORIES)}")
    if pri not in ALLOWED_PRIORITIES:
        enum_errors.append(f"priority='{pri}' 非法，必须为 {'/'.join(ALLOWED_PRIORITIES)}")
    if role not in ALLOWED_ASSIGNEE_ROLES:
        enum_errors.append(f"assignee_role='{role}' 非法，必须为 {'/'.join(ALLOWED_ASSIGNEE_ROLES)}")
    if enum_errors:
        return ValidationChainResult(
            passed=False,
            failed_step="enum_check",
            reason="; ".join(enum_errors),
        )

    try:
        parsed = TriageResponse.model_validate(
            {
                "category": cat,
                "priority": pri,
                "assignee_role": role,
                "summary": str(payload["summary"]),
                "reason": str(payload["reason"]),
            }
        )
    except ValidationError as exc:
        return ValidationChainResult(
            passed=False,
            failed_step="schema_check",
            reason=f"Schema 校验失败: {exc}",
        )

    return ValidationChainResult(passed=True, output=parsed)


class TriageServiceError(Exception):
    """分诊服务异常基类，携带 HTTP 状态码与双重试计数。"""

    def __init__(
        self,
        status_code: int,
        message: str,
        network_retries: int,
        validation_retries: int,
    ) -> None:
        super().__init__(message)
        self.status_code = status_code
        self.network_retries = network_retries
        self.validation_retries = validation_retries


@dataclass
class TriageExecutionResult:
    """分诊完整执行结果（包含独立计数的网络重试与校验自纠次数）。"""

    response: TriageResponse
    network_retries: int
    validation_retries: int
    latency_ms: float


class TriageEngine:
    """工单分诊执行引擎：网络重试与校验自纠重试严格分开计数。"""

    def __init__(
        self,
        chat_client: TriageChatClient,
        network_max_retries: int = 1,
        validation_max_retries: int = 1,
    ) -> None:
        self.chat_client = chat_client
        self.network_max_retries = network_max_retries
        self.validation_max_retries = validation_max_retries

    def run(self, title: str, description: str) -> TriageExecutionResult:
        messages: list[dict[str, str]] = [
            {"role": "system", "content": TRIAGE_SYSTEM_PROMPT},
            {
                "role": "user",
                "content": f"工单标题：{title.strip()}\n工单描述：{description.strip()}",
            },
        ]

        network_retries = 0
        validation_retries = 0
        t0 = time.perf_counter()

        while True:
            try:
                raw_output = self.chat_client.chat(messages)
            except httpx.TimeoutException as exc:
                if network_retries < self.network_max_retries:
                    network_retries += 1
                    continue
                raise TriageServiceError(
                    status_code=504,
                    message=f"分诊调用模型网关超时（网络重试 {network_retries} 次后失败）: {exc}",
                    network_retries=network_retries,
                    validation_retries=validation_retries,
                ) from exc
            except httpx.HTTPStatusError as exc:
                code = exc.response.status_code
                retryable = code >= 500 or code == 429
                if retryable and network_retries < self.network_max_retries:
                    network_retries += 1
                    continue
                raise TriageServiceError(
                    status_code=502,
                    message=f"分诊网关返回 HTTP {code}（网络重试 {network_retries} 次）",
                    network_retries=network_retries,
                    validation_retries=validation_retries,
                ) from exc
            except (httpx.HTTPError, RuntimeError) as exc:
                if network_retries < self.network_max_retries:
                    network_retries += 1
                    continue
                raise TriageServiceError(
                    status_code=502,
                    message=f"分诊网关通信异常（网络重试 {network_retries} 次）: {exc}",
                    network_retries=network_retries,
                    validation_retries=validation_retries,
                ) from exc

            v_res = validate_triage_output(raw_output)
            if v_res.passed and v_res.output is not None:
                elapsed_ms = round((time.perf_counter() - t0) * 1000.0, 2)
                return TriageExecutionResult(
                    response=v_res.output,
                    network_retries=network_retries,
                    validation_retries=validation_retries,
                    latency_ms=elapsed_ms,
                )

            # 校验失败：仅消耗 validation_max_retries（最多自纠 1 次）
            if validation_retries < self.validation_max_retries:
                validation_retries += 1
                messages = [
                    *messages,
                    {"role": "assistant", "content": raw_output},
                    {
                        "role": "user",
                        "content": (
                            f"上一次输出未通过校验（失败步骤：{v_res.failed_step}，"
                            f"原因：{v_res.reason}）。请严格修正并重新只输出一个合法纯 JSON 对象。"
                        ),
                    },
                ]
                continue

            raise TriageServiceError(
                status_code=502,
                message=(
                    f"分诊输出校验失败（步骤：{v_res.failed_step}，"
                    f"自纠重试 {validation_retries} 次仍未通过）：{v_res.reason}"
                ),
                network_retries=network_retries,
                validation_retries=validation_retries,
            )
