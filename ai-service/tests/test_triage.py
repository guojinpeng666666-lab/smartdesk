"""模块 6 离线单元测试：校验链拦截非法 JSON/枚举外分类、最多 1 次自纠、双重试计数隔离与超时处理。"""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

import httpx
from fastapi.testclient import TestClient

from app.main import create_app
from app.triage_service import (
    ALLOWED_CATEGORIES,
    TriageEngine,
    TriageServiceError,
)


class ScriptedChatClient:
    """按预设序列返回响应或抛出异常的模拟多轮对话客户端。"""

    def __init__(self, steps: list[str | Exception]) -> None:
        self.model = "amd-tokenlab/DeepSeek-V4-Flash"
        self._steps = list(steps)
        self.calls = 0
        self.histories: list[list[dict[str, str]]] = []

    def chat(self, messages: list[dict[str, str]]) -> str:
        self.calls += 1
        self.histories.append(list(messages))
        item = self._steps.pop(0)
        if isinstance(item, Exception):
            raise item
        return item


def test_triage_invalid_json_self_corrects_once_and_passes() -> None:
    valid_json = json.dumps(
        {
            "category": "VPN",
            "priority": "HIGH",
            "assignee_role": "L2",
            "summary": "SSL VPN 拨号卡在 98% 无法获取 IP",
            "reason": "VPN 客户端接入异常且阻断远程办公，需 L2 排查地址池或虚拟网卡",
        },
        ensure_ascii=False,
    )
    client = ScriptedChatClient(["```json\n{\"category\":\"VPN\"}\n```", valid_json])
    app = create_app(triage_client=client)

    with TestClient(app) as tc:
        resp = tc.post(
            "/api/triage",
            json={"title": "VPN 连不上", "description": "卡在 98%"},
        )

    assert resp.status_code == 200
    body = resp.json()
    assert body["category"] == "VPN"
    assert body["priority"] == "HIGH"
    assert body["assignee_role"] == "L2"
    assert client.calls == 2
    # 确认第二次把校验失败原因带入对话
    assert "未通过校验" in client.histories[1][-1]["content"]


def test_triage_out_of_enum_category_self_corrects_or_fails_after_one_retry() -> None:
    bad_enum_1 = json.dumps(
        {
            "category": "网络故障",
            "priority": "HIGH",
            "assignee_role": "L1",
            "summary": "有线断网",
            "reason": "网线已插但无连接",
        },
        ensure_ascii=False,
    )
    fixed = json.dumps(
        {
            "category": "NETWORK",
            "priority": "HIGH",
            "assignee_role": "L1",
            "summary": "有线断网无法访问",
            "reason": "局域网接入异常",
        },
        ensure_ascii=False,
    )
    # 1 次自纠成功
    c1 = ScriptedChatClient([bad_enum_1, fixed])
    res = TriageEngine(c1, network_max_retries=1, validation_max_retries=1).run("断网", "插上网线仍无法访问")
    assert res.response.category == "NETWORK"
    assert res.validation_retries == 1
    assert res.network_retries == 0

    # 连续两次枚举非法：自纠最多 1 次后直接报错，不会无限重试
    c2 = ScriptedChatClient([bad_enum_1, bad_enum_1, fixed])
    app = create_app(triage_client=c2)
    with TestClient(app) as tc:
        resp = tc.post("/api/triage", json={"title": "断网", "description": "有线断网"})
    assert resp.status_code == 502
    assert "自纠重试 1 次" in resp.json()["detail"]
    assert c2.calls == 2


def test_triage_timeout_uses_network_budget_separately_and_returns_504() -> None:
    # 第一次超时的网络重试耗尽 1 次网络预算，仍不影响校验重试预算的独立性
    timeout_exc = httpx.ReadTimeout("gateway timed out")
    c_timeout = ScriptedChatClient([timeout_exc, timeout_exc])
    app = create_app(triage_client=c_timeout)

    with TestClient(app) as tc:
        resp = tc.post("/api/triage", json={"title": "蓝屏", "description": "无法开机"})

    assert resp.status_code == 504
    assert "网络重试 1 次" in resp.json()["detail"]
    assert c_timeout.calls == 2

    # 混合场景：1 次网络超时 + 1 次校验失败 + 1 次自纠成功 -> 两个计数器分开记录
    bad_json = "not a json"
    ok_json = json.dumps(
        {
            "category": "HARDWARE",
            "priority": "HIGH",
            "assignee_role": "L2",
            "summary": "笔记本蓝屏无法开机",
            "reason": "硬件或系统严重故障",
        },
        ensure_ascii=False,
    )
    mixed = ScriptedChatClient([httpx.ReadTimeout("timeout once"), bad_json, ok_json])
    engine = TriageEngine(mixed, network_max_retries=1, validation_max_retries=1)
    result = engine.run("笔记本蓝屏", "开机蓝屏且异响")
    assert result.network_retries == 1
    assert result.validation_retries == 1
    assert result.response.category == "HARDWARE"


def test_eval_dataset_schema_and_coverage() -> None:
    eval_path = Path(__file__).resolve().parent / "triage_eval_cases.json"
    cases: list[dict[str, Any]] = json.loads(eval_path.read_text(encoding="utf-8"))
    assert len(cases) == 12
    cats = {c["expected_category"] for c in cases}
    assert cats == set(ALLOWED_CATEGORIES)
    boundary_count = sum(1 for c in cases if c.get("boundary") is True)
    assert boundary_count >= 2
