"""模块 0 AI 服务骨架健康检查测试。"""

from fastapi.testclient import TestClient

from app.main import app

client = TestClient(app)


def test_health() -> None:
    """验证 /health 返回 200 与服务标识。"""
    resp = client.get("/health")
    assert resp.status_code == 200
    assert resp.json() == {"status": "ok", "service": "smartdesk-ai-service"}
