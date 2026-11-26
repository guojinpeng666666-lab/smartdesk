# SmartDesk P0 架构与模块记录

## 总体架构

- `server-java` (Spring Boot 3.5.16 + MyBatis + MySQL 8.0)：负责 RBAC/JWT 认证、工单状态机、审计日志（`TICKET`/`KB_DOC` 共用）、知识库文档管理、AI 编排降级与 `ai_call_log` 留痕，并托管 `web/` 静态页面。
- `ai-service` (FastAPI + Chroma + `BAAI/bge-small-zh-v1.5`)：负责 Markdown 标题层级切片、按上线清单重建 Chroma 索引、防幻觉三件套（0.35 阈值拒答 + 生成侧拒答 + 强制引用）。
- `web`：纯静态 HTML/CSS/JS，只通过同源 REST API 与 `server-java` 通信。
- Redis：P0 暂不启用，留待 P1 异步队列。

## 模块推进记录（P0 全部完成）

0. 环境核查与双工程脚手架（已完成）
1. Java — RBAC 与登录（已完成）
2. Java — 工单与状态机（已完成）
3. Java — 知识库文档管理（已完成）
4. Python — 知识问答服务（已完成）
5. 打通 — Java AI 编排层 + 最小前端（已完成）
