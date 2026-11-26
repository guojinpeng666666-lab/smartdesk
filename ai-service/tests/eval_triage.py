"""模块 6 真实评估脚本：执行 12 条分诊评估集，严格限制真实网关调用 <= 15 次并汇总结果。"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from app.ingest import DEFAULT_CONFIG_PATH, load_config
from app.triage_service import MagpieChatClient, TriageEngine, TriageServiceError

MAX_REAL_CALLS = 15


class BudgetedChatClient:
    """在真实 Magpie 客户端外包装硬性调用上限保护。"""

    def __init__(self, inner: MagpieChatClient, max_calls: int = MAX_REAL_CALLS) -> None:
        self._inner = inner
        self.model = inner.model
        self.max_calls = max_calls
        self.calls = 0

    def chat(self, messages: list[dict[str, str]]) -> str:
        if self.calls >= self.max_calls:
            raise RuntimeError(f"已达真实调用上限 {self.max_calls} 次，终止后续调用")
        self.calls += 1
        return self._inner.chat(messages)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="SmartDesk 分诊评估脚本")
    parser.add_argument("--case-ids", nargs="+", help="仅评估指定用例 ID")
    parser.add_argument("--max-calls", type=int, default=MAX_REAL_CALLS, help="本次真实调用硬上限")
    args = parser.parse_args(argv)

    cfg = load_config(DEFAULT_CONFIG_PATH)
    llm_cfg = cfg.get("llm", {})
    raw_client = MagpieChatClient(
        base_url=llm_cfg.get("base_url", "http://127.0.0.1:3425/v1"),
        model=llm_cfg.get("model", "amd-tokenlab/DeepSeek-V4-Flash"),
        api_key_env=llm_cfg.get("api_key_env", "AI_GATEWAY_API_KEY"),
        fallback_api_key_env=llm_cfg.get("fallback_api_key_env", "MAGPIE_API_KEY"),
        timeout_seconds=float(llm_cfg.get("timeout_seconds", 120)),
        max_tokens=512,
    )
    budgeted = BudgetedChatClient(raw_client, max_calls=args.max_calls)
    engine = TriageEngine(budgeted, network_max_retries=1, validation_max_retries=1)

    cases_path = Path(__file__).resolve().parent / "triage_eval_cases.json"
    cases = json.loads(cases_path.read_text(encoding="utf-8"))
    if args.case_ids:
        wanted = set(args.case_ids)
        cases = [c for c in cases if c["id"] in wanted]

    results: list[dict[str, object]] = []
    cat_ok = 0
    pri_ok = 0
    both_ok = 0
    total_net_retries = 0
    total_val_retries = 0

    for case in cases:
        cid = case["id"]
        try:
            exec_res = engine.run(case["title"], case["description"])
            out = exec_res.response.model_dump()
            total_net_retries += exec_res.network_retries
            total_val_retries += exec_res.validation_retries

            c_match = out["category"] == case["expected_category"]
            p_match = out["priority"] == case["expected_priority"]
            if c_match:
                cat_ok += 1
            if p_match:
                pri_ok += 1
            if c_match and p_match:
                both_ok += 1

            results.append(
                {
                    "id": cid,
                    "boundary": case.get("boundary", False),
                    "expected_category": case["expected_category"],
                    "expected_priority": case["expected_priority"],
                    "actual": out,
                    "category_match": c_match,
                    "priority_match": p_match,
                    "network_retries": exec_res.network_retries,
                    "validation_retries": exec_res.validation_retries,
                    "latency_ms": exec_res.latency_ms,
                }
            )
        except TriageServiceError as exc:
            total_net_retries += exc.network_retries
            total_val_retries += exc.validation_retries
            results.append(
                {
                    "id": cid,
                    "boundary": case.get("boundary", False),
                    "expected_category": case["expected_category"],
                    "expected_priority": case["expected_priority"],
                    "error": str(exc),
                    "category_match": False,
                    "priority_match": False,
                    "network_retries": exc.network_retries,
                    "validation_retries": exc.validation_retries,
                }
            )

    total = len(cases)
    report = {
        "model": raw_client.model,
        "total_cases": total,
        "real_llm_calls": budgeted.calls,
        "overall_accuracy": round(both_ok / total * 100, 2),
        "category_accuracy": round(cat_ok / total * 100, 2),
        "priority_accuracy": round(pri_ok / total * 100, 2),
        "both_correct": both_ok,
        "category_correct": cat_ok,
        "priority_correct": pri_ok,
        "total_network_retries": total_net_retries,
        "total_validation_retries": total_val_retries,
        "results": results,
    }
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    sys.exit(main())
