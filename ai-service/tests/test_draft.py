"""模块 9 工单回复草稿离线单元测试：有依据含引用、无依据走补充信息分支、网关异常报 502。"""

from __future__ import annotations

from typing import Any

import httpx
from fastapi.testclient import TestClient

from app.main import create_app


class StaticRetriever:
    """可控检索返回结果的模拟检索器。"""

    def __init__(self, hits: list[dict[str, Any]]) -> None:
        self._hits = hits

    def retrieve(self, question: str, top_k: int) -> list[dict[str, Any]]:
        return self._hits[:top_k]


class RecordingLLMClient:
    """记录 prompt 并返回预设草稿的模拟大模型客户端。"""

    def __init__(self, reply: str | Exception) -> None:
        self.model = "amd-tokenlab/DeepSeek-V4-Flash"
        self._reply = reply
        self.calls: list[tuple[str, str]] = []

    def generate(self, system_prompt: str, user_prompt: str) -> str:
        self.calls.append((system_prompt, user_prompt))
        if isinstance(self._reply, Exception):
            raise self._reply
        return self._reply


def test_draft_grounded_includes_citations() -> None:
    retriever = StaticRetriever(
        [
            {
                "text": "请检查 SSL VPN 客户端是否填写完整域账号，报错 401 请确认密码与令牌同步。",
                "metadata": {"file": "vpn.md", "heading": "401 排查"},
                "similarity": 0.82,
            }
        ]
    )
    llm = RecordingLLMClient(
        "您好，已收到您反馈的 VPN 401 问题，建议按以下步骤排查：\n"
        "1. 确认登录时使用完整域账号与最新密码 [1]；\n"
        "2. 核对 MFA 动态令牌时间是否同步 [1]。"
    )
    app = create_app(retriever=retriever, llm_client=llm)

    with TestClient(app) as client:
        resp = client.post(
            "/api/draft",
            json={"title": "SSL VPN 报错 401", "description": "短域账号无法认证"},
        )

    assert resp.status_code == 200
    data = resp.json()
    assert data["refused_grounding"] is False
    assert "[1]" in data["draft"]
    assert len(data["citations"]) == 1
    assert data["citations"][0]["file"] == "vpn.md"
    assert len(llm.calls) == 1
    assert "参考资料" in llm.calls[0][1]


def test_draft_no_grounding_returns_info_request_draft() -> None:
    # 最高相似度低于 0.35 阈值，触发无依据分支
    retriever = StaticRetriever(
        [
            {
                "text": "VPN 排查说明",
                "metadata": {"file": "vpn.md", "heading": "概述"},
                "similarity": 0.18,
            }
        ]
    )
    llm = RecordingLLMClient(
        "您好，非常抱歉，当前知识库暂无相关处理指引。\n"
        "为便于进一步核查，请补充以下信息：\n"
        "1. 问题发生的具体地点与时间；\n"
        "2. 相关现场照片或详细描述。"
    )
    app = create_app(retriever=retriever, llm_client=llm)

    with TestClient(app) as client:
        resp = client.post(
            "/api/draft",
            json={"title": "公司食堂今天中午有什么菜？", "description": "想问下二楼窗口菜单"},
        )

    assert resp.status_code == 200
    data = resp.json()
    assert data["refused_grounding"] is True
    assert data["citations"] == []
    assert "抱歉" in data["draft"]
    assert "补充" in data["draft"]
    assert len(llm.calls) == 1
    assert "需要补充的信息清单" in llm.calls[0][0]


def test_draft_missing_citation_falls_back_to_refused_grounding() -> None:
    retriever = StaticRetriever(
        [
            {
                "text": "802.1X 证书过期处理流程",
                "metadata": {"file": "wifi.md", "heading": "802.1X"},
                "similarity": 0.78,
            }
        ]
    )
    # 模型漏标引用编号 [1] 时，自动兜底到无依据补充信息草稿
    llm = RecordingLLMClient("请尝试重启电脑并重新连接无线网络。")
    app = create_app(retriever=retriever, llm_client=llm)

    with TestClient(app) as client:
        resp = client.post(
            "/api/draft",
            json={"title": "Wi-Fi 无法连接", "description": "802.1X 认证失败"},
        )

    assert resp.status_code == 200
    data = resp.json()
    assert data["refused_grounding"] is True
    assert data["citations"] == []
    assert "补充" in data["draft"]


def test_draft_gateway_error_returns_502() -> None:
    retriever = StaticRetriever([])
    llm = RecordingLLMClient(httpx.ReadTimeout("gateway timeout"))
    app = create_app(retriever=retriever, llm_client=llm)

    with TestClient(app) as client:
        resp = client.post(
            "/api/draft",
            json={"title": "未知问题", "description": "网关超时测试"},
        )

    assert resp.status_code == 502
