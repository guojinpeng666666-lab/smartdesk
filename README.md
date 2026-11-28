# SmartDesk 企业 IT 智能服务台（P0）

[![CI](https://github.com/guojinpeng666666-lab/smartdesk/actions/workflows/ci.yml/badge.svg)](https://github.com/guojinpeng666666-lab/smartdesk/actions/workflows/ci.yml)

双工程架构的企业 IT 智能服务台：**Java 业务服务（Spring Boot 3.5.x）+ Python AI 服务（FastAPI）+ 原生静态前端**。

## 架构图

```text
+-------------------------------------------------------------------+
|                   web/ (原生 HTML / CSS / JS)                     |
|         登录页 · 智能问答页(加载计时/引用/拒答/降级) · 工单页     |
+---------------------------------+---------------------------------+
                                  | REST (JWT Bearer, 同源 :8080)
                                  v
+-------------------------------------------------------------------+
|             server-java (Spring Boot 3.5.16, JDK 24, :8080)       |
|  - RBAC + JWT 认证 (EMPLOYEE / L1 / L2 / ADMIN)                   |
|  - 工单状态机 (NEW -> TRIAGED -> PROCESSING -> WAITING_CONFIRM    |
|                 -> RESOLVED -> CLOSED) + 审计日志 (audit_log)     |
|  - 知识库元数据管理 (kb_doc) + Markdown 落盘 (docs/kb/)           |
|  - AI 编排层 (/api/ask, 可配置超时默认60s) + 调用留痕(ai_call_log)|
+------------------+-------------------------------+----------------+
                   | MyBatis                       | HTTP (超时降级)
                   v                               v
+----------------------------+     +--------------------------------+
|  MySQL 8.0 (127.0.0.1:3306)|     | ai-service (FastAPI, :8100)    |
|  库: smartdesk             |     | - /api/kb/reindex (上线清单)   |
|  表: sys_user, ticket,     |     | - /api/qa (BGE-small-zh +      |
|      audit_log, kb_doc,    |     |   Chroma + 防幻觉三件套)       |
|      ai_call_log           |     +---------------+----------------+
+----------------------------+                     |
                                                   v
                                   +--------------------------------+
                                   | Magpie 网关 (:3425/v1)         |
                                   | 模型: DeepSeek-V4-Flash        |
                                   +--------------------------------+
```

> **Redis 说明**：P0 阶段不启用，待 P1 引入异步分诊与 SLA 队列时再接入。

## 目录结构

```text
smartdesk/
├─ server-java/     # Spring Boot 3.5.x 业务服务（端口 8080，托管 web/）
├─ ai-service/      # FastAPI 知识问答服务（端口 8100）
├─ web/             # 原生 HTML/CSS/JS 前端静态页
├─ docs/            # 架构文档与知识库 Markdown 目录 (docs/kb/)
├─ scripts/         # 本机 MySQL 建库初始化脚本 (init_db.py)
└─ README.md
```

## 环境准备与数据库初始化

1. 本机依赖：JDK 24（`JAVA_HOME`）、Maven 3.9+、Python 3.12+/3.13（`uv`）、MySQL 8.0（`127.0.0.1:3306`）、Magpie 网关（`http://127.0.0.1:3425/v1`）。
2. 初始化 MySQL 数据库与专用账号 `smartdesk_app`（密码通过终端或环境变量输入，不落盘进代码）：

```powershell
.\ai-service\.venv\Scripts\python.exe scripts\init_db.py
```

3. 复制 [application-local.yml.example](server-java/src/main/resources/application-local.yml.example) 为 `server-java/src/main/resources/application-local.yml`（已在 `.gitignore` 中），填入本机 `smartdesk_app` 密码和 `smartdesk.jwt.secret`（不少于 32 字符）。

## 两个服务的启动方式

### 1. 启动 Python AI 服务（端口 8100）

```powershell
cd ai-service
$env:HF_ENDPOINT="https://hf-mirror.com"
.\start-ai.bat
```

健康检查：`GET http://127.0.0.1:8100/health`

### 2. 启动 Java 业务服务（端口 8080，含前端静态页）

```powershell
cd server-java
mvn -DskipTests package
.\start-java.bat
```

- 健康检查：`GET http://127.0.0.1:8080/api/health`
- 前端访问：`http://127.0.0.1:8080/`
- 可选参数：通过 `--smartdesk.ai.timeout-seconds=60` 或环境变量 `AI_TIMEOUT_SECONDS` 调整调用 Python 的超时秒数。

## 种子账号（仅限本地开发测试）

系统首次启动由 `SeedUserRunner` 以 BCrypt 哈希幂等初始化以下 4 个角色账号（代码中不保存明文口令，初始开发口令已在阶段汇报中给出，生产环境请立即重置）：

| 用户名 | 角色 | 部门 | 说明 |
| :--- | :--- | :--- | :--- |
| `employee1` | `EMPLOYEE` | 研发部 | 普通员工（仅看自己工单、上线知识库、提问） |
| `l1_support` | `L1` | IT服务台 | 一线支持（看全部工单、分诊、指派、流转） |
| `l2_engineer` | `L2` | 基础架构组 | 二线工程师（看全部工单、处理、流转） |
| `admin` | `ADMIN` | IT管理部 | 管理员（用户创建、知识库上传/上下线、重建索引） |

## 核心接口清单

### Java 业务服务（`http://127.0.0.1:8080`）

- **基础与认证**
  - `GET /api/health`：健康检查（公开）
  - `POST /api/auth/login`：账号密码登录，签发 JWT（公开）
  - `GET /api/auth/me`：当前用户信息（需登录）
  - `POST /api/admin/users`、`GET /api/admin/users`：创建/查询用户（限 `ADMIN`）
- **工单与审计**
  - `POST /api/tickets`：创建工单（初始 `NEW`）
  - `GET /api/tickets`：工单列表（`EMPLOYEE` 仅见本人，`L1/L2/ADMIN` 见全部）
  - `GET /api/tickets/{id}`、`GET /api/tickets/{id}/logs`：工单详情与审计日志
  - `POST /api/tickets/{id}/assign`：指派处理人并写 `ASSIGN` 审计日志
  - `POST /api/tickets/{id}/transition`：严格状态机流转并写 `TRANSITION` 审计日志
- **知识库管理**
  - `POST /api/kb/docs`：上传 `.md` 文档（限 `ADMIN`，最大 1MB，存 `docs/kb/`）
  - `GET /api/kb/docs`、`GET /api/kb/docs/{id}`：列表与正文读取（非管理员仅可见 `ONLINE`，`OFFLINE` 返回 404）
  - `POST /api/kb/docs/{id}/online`、`POST /api/kb/docs/{id}/offline`：上线/下线（限 `ADMIN`，写 `KB_DOC` 审计日志）
  - `GET /api/kb/docs/{id}/logs`：查询文档审计日志（限 `ADMIN`）
  - `POST /api/kb/reindex`：将 `ONLINE` 文档清单同步至 Python 服务重建索引（限 `ADMIN`）
- **AI 编排与留痕**
  - `POST /api/ask`：转发提问至 AI 服务，失败或超时降级返回「AI 暂不可用，请直接提交工单」，全量记录 `ai_call_log`
  - `GET /api/ask/logs`：查询 `ai_call_log` 调用日志

### Python AI 服务（`http://127.0.0.1:8100`）

- `GET /health`：健康检查
- `POST /api/kb/reindex`：按传入 `file_paths`（或默认目录）切分并重建 Chroma 索引
- `POST /api/qa`：本地 `BAAI/bge-small-zh-v1.5` 检索 + 防幻觉三件套（`<0.35` 阈值拒答、生成侧拒答、强制引用编号）

## 已知限制（P0 边界，留待 P1）

1. **未实现 P1 能力**：智能分诊推荐、相似工单检索、SLA 计时与告警、统计报表、Redis 异步队列均未实现。
2. **模型网关耗时波动**：本机 `amd-tokenlab/DeepSeek-V4-Flash` 生成长答案通常需要 7~40 秒，偶发超过 60 秒；超过 `smartdesk.ai.timeout-seconds` 配置时会触发「AI 暂不可用，请直接提交工单」降级提示，不影响工单提交。
3. **测试范围**：自动化单测使用 H2 MySQL 兼容模式与 Mock AI/Embedder；真实联调已覆盖本机 MySQL 8.0 与 Magpie 网关（各模块按纪律控制真实调用次数）。
