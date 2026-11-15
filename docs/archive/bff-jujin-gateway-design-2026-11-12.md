# BFF + jujin-agent + Token Gateway 多用户交易 App 架构方案（历史 v2）

> **已归档 / 已废弃（2026-11-15）**
> 本文是 2026-11-12 的历史设计，建立在“Token Gateway 独立、BFF 持有 provider key”的假设上。
> 该假设已被推翻：provider key、LLM 调用、计价和账单归 Agent；BFF 只保留身份、钱包和支付；
> Token Gateway 不再是独立服务。
>
> 当前目标架构：`../architecture.md`
> 当前聊天契约：`../bff-agent-chat-contract.md`
> **不要按本文实施。**

> 状态：历史设计稿 v2（2026-11-12，已废弃）
> 范围：手机交易 App 作为前端，jujin-agent 作为内部 LLM 内容/分析引擎
> 目标：多用户、账户隔离、按用户计量 Token、可计费、可逐步上线

> **v2 决策：共享多租户 engine + 共享 Postgres/shared schema。**
> 不做每租户 schema/库，不默认启用 RLS；50k 活跃客户按单主 + 读副本 + 分区设计即可。
> 每租户 sandbox 只作为企业/强隔离客户的例外，不作为默认部署形态。

**v1 → v2 主要修订：**

- 默认部署从“每租户 sandbox”改为“共享 engine 多副本”；
- 数据库从“可讨论每租户 schema/库”收敛为“共享 schema + account_id”；
- 明确 50k 活跃用户不是分库理由，瓶颈在 LLM 并发/配额/网关；
- 新增 `jujin-agent-engine` 新工程形态，强调复用领域模块、不 fork 仓库；
- 补充 Freeway Cloud 能力映射与共享 engine 容量规划；
- 真实交易、BFF、Token Gateway 各自独立，不塞进 agent。

---

## 1. 目标与非目标

### 1.1 目标

1. 手机 App 用户可以注册、登录，并绑定一个或多个 jujin-agent 账户工作区。
2. 用户之间的数据、会话、运行态、定时任务严格隔离。
3. jujin-agent 只作为内部内容/分析引擎，不承担用户身份、资金和真实交易。
4. 所有 LLM 调用经过 Token Gateway，按 user/account/request 归集用量。
5. 支持余额/套餐/配额、预扣与结算、账单查询、支付回调。
6. 第一阶段即可上线聊天、诊断、报告、文档分析；真实交易后续接入。

### 1.2 非目标

- 第一阶段不做真实券商下单、订单路由、清结算。
- 第一阶段不把 jujin-agent 变成交易/计费平台；只把它改造成共享多租户内容引擎。
- 第一阶段不做复杂投顾合规流程；但架构上必须留出审计、免责声明和权限边界。
- 不把 LLM 供应商 key 暴露给手机或 agent engine。

---

## 2. 结论摘要

采用三层边界：

```text
手机 App
   │ HTTPS + 用户 token
   ▼
BFF / 交易控制面
   ├─ 注册登录、用户/账户归属
   ├─ 余额、套餐、Token 配额、支付
   ├─ 真实持仓、订单、券商/OMS
   ├─ 限流、审计、推送
   │
   │ 内部签名租户 token（userId + accountId + requestId）
   ▼
jujin-agent（共享多租户 engine）
   ├─ 聊天 / 诊断 / 报告 / 文档分析
   ├─ 分析记忆 / 诊断历史 / 会话
   └─ LLM 调用（只出流量，不持有供应商 key）
          │
          ▼
   Token Gateway
      ├─ 租户鉴权、模型白名单
      ├─ 记录 prompt/completion/cache tokens
      ├─ 执行额度/预扣
      └─ 调用 LLM Provider
```

- **BFF 是唯一公网入口**。
- **jujin-agent 是内部内容引擎**，不直接对手机提供服务。
- **Token Gateway 是 LLM 唯一出口**，用量以网关为准，不以 agent 进程内计数器为准。

默认采用**共享多租户 jujin-agent engine + 共享 Postgres**；每租户 sandbox 只保留给高隔离/企业客户，不作为规模方案。

---

## 3. 组件职责

### 3.1 BFF（交易 App 控制面）

必须负责：

- 注册、登录、会话、JWT/refresh token；
- 用户表、账户表、账户归属、账户状态；
- 订阅/套餐/钱包/余额/Token 配额；
- 真实持仓、订单、成交、券商/OMS 编排；
- 支付渠道、发票、退款、对账；
- 按用户限流、风控、审计；
- 业务状态快照（画像、自选、持仓）提供给 agent；
- 调用 jujin-agent 并转发 SSE 事件；
- 用户端用量查询、账单查询。

不负责：

- 行情采集、诊断 DAG、LLM 推理、报告生成；
- 代替 jujin-agent 维护分析记忆；
- 保存 LLM 供应商 key 的明文到手机。

### 3.2 jujin-agent（内容/分析引擎）

保留：

- AgentLoop、工具调用、审批、ActionGrounding；
- 行情/新闻/文档/PDF/网页检索；
- deep_diagnosis、报告、批量分析；
- 诊断历史、分析记忆、聊天会话、run；
- SSE 事件与取消/中断。

新增/调整：

- 只开内部 API，关闭公网 API；
- 校验 BFF 签发的内部租户 token；
- 每请求使用明确的 accountId，不依赖进程级 `current`；
- 业务状态（画像、自选、真实持仓）改为 BFF 的快照/只读适配；
- 不再执行虚拟组合交易；真实交易只由 BFF/OMS 执行；
- 不持有 LLM 供应商 key，改用 Token Gateway token。

### 3.3 Token Gateway

必须负责：

- 验证短期网关 token（租户、账户、请求、模型白名单）；
- 调用 LLM Provider；
- 解析 usage（OpenAI 兼容字段、Anthropic 缓存字段）；
- 写入 usage event（权威流水）；
- 执行硬额度/预扣（reservation）；
- 限流、超时、重试策略、熔断；
- 隐藏供应商 key。

不负责：

- 用户登录；
- 交易和持仓；
- 定价策略的最终账单（网关记原始 usage，Billing 计算金额）；
- 业务内容质量。

### 3.4 共享基础设施

- 公共行情/财务/新闻数据：只读共享，不按用户复制。
- 对象存储：用户投喂文件、报告、导出物。
- Postgres：BFF 用户/账户/计费/订单；agent 的会话、诊断、记忆、usage 也落共享 schema。
  不按租户分库/分 schema —— 50k 活跃用户不是数据库规模问题，分库会把迁移、连接池、备份和跨租户统计变复杂。
- Redis：配额、限流、短期会话、分布式锁。
- 消息队列：usage event、长任务、账单聚合。
- 监控/日志/追踪：按 tenant 打标并脱敏。

### 3.5 新工程形态：jujin-agent-engine

不要 fork 整个仓库复制一份改。建议在同一 Maven 多模块工程中新增一个**云引擎部署单元**：

```text
jujin-agent/
├── jujin-agent-market       # 复用：行情/新闻/财务
├── jujin-agent-content      # 复用：抓取/PDF/文档/证据
├── jujin-agent-assess       # 复用：诊断/分析
├── jujin-agent-quant        # 复用：因子/回测
├── jujin-agent-harness      # 复用：AgentLoop/工具/接地
├── jujin-agent-abilities    # 复用：聊天/报告/定时任务
├── jujin-agent-runtime      # 复用：工具契约/事件
├── jujin-agent-engine-api   # 新增：内部 API + 租户契约
├── jujin-agent-engine-app   # 新增：无桌面/CLI 的云启动程序
├── jujin-agent-app          # 保留：本地桌面/单机版
└── jujin-agent-cli          # 保留：本地 CLI/TUI
```

原则：

- **领域能力复用**：不复制 market/content/assess/quant/harness；
- **运行时外壳重写**：engine 不再使用本地 `AccountStore.current`、固定 `main` 会话和本地文件存储；
- **BFF、Token Gateway 独立服务**：不要塞进 engine；
- **本地版与云版共存**：桌面/单机继续用 `jujin-agent-app`，云版走 `engine-app`，避免两条产品互相拖累。

---

## 4. 租户与身份模型

### 4.1 核心表

```text
user
  id, email/phone, password_hash/oauth_subject, status, created_at

account
  id, owner_user_id, name, default_market, status, created_at
  -- 一个 user 可以有多个 account（实盘/模拟/家人组合）

account_member (可选)
  account_id, user_id, role, created_at
  -- 如果未来支持家庭共享/投顾协作

subscription / wallet / usage
  -- 属于 user；token 用量同时记 account_id
```

- `accountId` 是 **jujin-agent 的租户分区键**，不是用户身份。
- `userId` 是计费主体；一个用户多个账户时，用量可按账户拆分、按用户汇总。
- 客户端永远不能自己决定 accountId。

### 4.2 内部租户 token

BFF 调用 jujin-agent / Token Gateway 时签发短期 JWT：

```json
{
  "iss": "bff",
  "aud": "jujin-agent",
  "sub": "user_123",
  "account_id": "acc_456",
  "request_id": "req_789",
  "scope": ["chat", "diagnose", "report"],
  "exp": 1700000000
}
```

规则：

- BFF 用私钥签名，agent/gateway 用公钥验证；
- 有效期建议 60–300 秒；
- agent 必须校验 `aud`、`exp`、`account_id`，不能只信 header；
- BFF 与 agent/gateway 之间走 mTLS 或私有网络；
- agent 不向公网暴露端口。

**token audience 分开**：

- BFF → jujin-agent：`aud = jujin-agent`；
- jujin-agent → Token Gateway：`aud = jujin-gateway`。

两者不能混用；agent 不能拿自己的入站 token 去调网关，BFF 也不应把网关 token
下发给手机。

### 4.3 会话 ID

- 不再使用全局固定的 `main`；
- 会话 ID 由 BFF 或 agent 生成 UUID；
- 所有运行态 key 使用 `(accountId, sessionId)`，或确保 sessionId 全局唯一且校验 owner；
- 当前 `Sessions.main()`、`TurnRunner.running`、`AsyncTurns.running`、`ApprovalGrants`、`SessionStore.live` 等以 sessionId 为 key 的地方必须在多租户模式下修正。

### 4.4 数据库拓扑：共享 schema 是默认，不是行级 RLS 强制

**决策：一个 Postgres 集群 + 共享 schema + 每表 `account_id`。**

不是每租户一个 schema/库，也不是默认启用 PostgreSQL RLS。

| 方案 | 评价 |
|---|---|
| 共享 schema + `account_id` 列 | ✅ 默认。50k 活跃用户足够；迁移/备份/统计最简单 |
| 每租户 schema/库 | ❌ 过渡设计。迁移次数 × N、连接池 × N、备份/恢复/跨租户统计都变复杂 |
| PostgreSQL RLS | ⚪ 可选安全网，不作为性能/扩展手段；合规要求时再加 |
| 分库分表 | ⏳ 只有单表/单集群达到真实瓶颈才做，不是 50k 用户阶段 |

**为什么 50k 活跃用户不需要分库：**

- “活跃客户”不是“并发事务”；50k 活跃、1–5% 同时在线的量级，Postgres 很轻松；
- 交易服务器本身也常用 MySQL/Postgres 支撑同级客户量；
- jujin 的主要成本是 LLM 延迟和 token，不是数据库 TPS；
- 聊天/诊断的写入是低频、可批量、可分区的，不是高频订单流。

**必须做的不是分库，而是应用级租户约束：**

- 所有 repository 方法显式接收 `accountId`；
- SQL 必须带 `account_id = :accountId`；禁止裸查询；
- 组合索引以 `(account_id, created_at)` / `(account_id, id)` 开头；
- 缓存 key、队列 key、锁 key、对象存储路径都带 accountId；
- 用单测/架构测试禁止“没有 tenant 条件的查询”；
- 可选：后期加 RLS 作为纵深防御，但不把它当第一道隔离。

**表设计建议：**

- `account_id` 必填、不可空；
- 大表按月分区：`usage_event`、`session_event`、`message`、`audit_log`；
- 大文本/报告/文档正文放对象存储，DB 只存元数据和索引；
- 读多写少的公共行情数据独立库/缓存，不跟租户库混；
- 连接池用 PgBouncer；读副本承接统计查询；
- 50k 活跃用户先单主 + 读副本，不要提前上分片。

---

## 5. 数据归属与唯一真相

| 数据 | 唯一真相 | 说明 |
|---|---|---|
| 用户/登录/账户归属 | BFF | 不放 agent |
| 画像/风险等级 | BFF | agent 只读快照 |
| 自选股 | BFF | agent 只读快照；写操作走 BFF |
| 真实持仓/订单/成交 | BFF + 券商/OMS | agent 不写 |
| 订阅/余额/套餐 | BFF | 计费主体 |
| Token usage event | Token Gateway / Billing | 权威流水 |
| 聊天会话/事件流 | jujin-agent | 按 account 分区 |
| 诊断历史/分析记忆 | jujin-agent | 分析产物 |
| 报告/文档/导出物 | jujin-agent + 对象存储 | 可由 BFF 展示 |
| 公共行情/财务/新闻 | 共享数据层 | 只读 |

### 5.1 agent 业务工具的处理

当前 agent 有 `get_profile`、`list_watchlist`、`add_to_watchlist`、`setup_profile`、`portfolio_risk`、`PortfolioService.execute` 等工具。多用户交易 App 下：

- **读工具**：从 BFF 传入的 `BusinessContext` 快照读取，或调用 BFF 内部只读 API；
- **写工具**：返回 `DENIED`/“请通过 App 操作”，或把意图提交给 BFF，不允许直接写 agent 本地业务副本；
- **虚拟组合 execute**：只用于演示/模拟；真实交易 App 下关闭，避免与 BFF 真实持仓冲突；
- 这样避免“agent 自选”和“App 自选”两份数据。

### 5.2 分析产物保留在 agent

聊天、诊断、记忆、报告是 agent 的工作区数据，继续按 `accounts/<accountId>/` 分区。删除账户时需要：

1. BFF 标记账户删除；
2. 通知 agent 删除该租户工作区；
3. 删除对象存储/会话/报告；
4. 保留必要的审计记录（按合规要求脱敏/限期）。

---

## 6. 核心请求流程

### 6.1 聊天

```text
App
  → POST /v1/chat（用户 JWT）
BFF
  1. 验证用户
  2. 解析 accountId，校验 ownership
  3. 检查余额/配额
  4. 创建 requestId
  5. 向 Billing 预扣
  6. 调 POST /internal/v1/chat（内部租户 token）
jujin-agent
  7. 校验 token
  8. 读取该 account 的会话/记忆/业务快照
  9. 执行 agent turn；LLM 调 Token Gateway
Token Gateway
  10. 校验租户/额度
  11. 调 Provider，记录 usage
  12. 返回流
agent
  13. 输出 SSE 事件（text/tool/status）
BFF
  14. 转发 SSE 给 App
  15. 结算 usage，更新余额/账单
```

### 6.2 诊断

- BFF 提交 `POST /v1/diagnoses`；
- agent 以 `depth=light` 同步或 `full` run 异步执行；
- 结果按 account 存诊断历史；
- Token Gateway 记录分析师、辩论、PM 等全部 LLM 调用；
- BFF 返回诊断摘要/runId，不暴露内部存储路径。

### 6.3 定时任务

- 定时任务由 BFF 创建并归属 account；
- 共享 engine 下由 BFF 调度器通过内部 API 触发，agent 不扫描全局账户；
- 分布式调度用租约/认领，避免多副本重复触发；
- 无人值守写工具仍按白名单（如只允许 `save_report`）。

### 6.4 文档/PDF

- App 上传到 BFF/对象存储；
- BFF 通过内部接口把文件引用交给 agent；
- agent 读取/抽取，写入自己的文档库；
- 文件删除需同时清理 agent 物化副本和对象存储。

---

## 7. API 设计

### 7.1 公网 BFF API（示例）

```text
POST /v1/auth/register
POST /v1/auth/login
POST /v1/auth/refresh

GET  /v1/accounts
POST /v1/accounts
GET  /v1/accounts/{id}/portfolio

POST /v1/chat
GET  /v1/chat/sessions/{id}/events
POST /v1/chat/sessions/{id}/interrupt

POST /v1/diagnoses
GET  /v1/diagnoses/{id}

GET  /v1/usage?from=&to=
GET  /v1/billing/balance
POST /v1/billing/topup
POST /v1/billing/webhook/{provider}
```

- 所有接口要求用户 JWT；
- account 只能从 token/session 推导，不接受客户端任意 `accountId`；
- SSE 使用短时 ticket 或 cookie，不把长期 token 放 URL。

### 7.2 内部 agent API（示例）

```text
POST /internal/v1/chat
POST /internal/v1/diagnose
POST /internal/v1/report
GET  /internal/v1/sessions/{sessionId}/events
POST /internal/v1/sessions/{sessionId}/interrupt
DELETE /internal/v1/tenants/{accountId}
```

请求头：

```text
Authorization: Bearer <内部租户 JWT>
X-Request-Id: req_789
Content-Type: application/json
```

请求体包含业务上下文：

```json
{
  "sessionId": "s_abc",
  "message": "分析 600519",
  "businessContext": {
    "profile": {},
    "watchlist": ["600519"],
    "positions": [],
    "version": 42
  }
}
```

- agent 不信任 body 里的 accountId；只认 JWT。
- 业务上下文是 BFF 的快照，agent 不直接写回。

### 7.3 Token Gateway 接口

对 agent 暴露 OpenAI 兼容接口：

```text
POST /v1/chat/completions
```

额外头：

```text
Authorization: Bearer <网关租户 token>
X-Request-Id: req_789
X-Account-Id: acc_456（可由 token 推导，不单独信任）
```

- 网关只接受 agent 内部网络；
- 供应商 key 只在网关配置；
- 流式响应保留 usage 最后一帧；
- 网关写入 usage event。

---

## 8. Token 计量与计费

### 8.1 usage event

建议放 Billing 数据库（Postgres）：

```sql
CREATE TABLE usage_event (
  id                BIGSERIAL PRIMARY KEY,
  event_id          VARCHAR(64) NOT NULL UNIQUE,
  user_id           VARCHAR(64) NOT NULL,
  account_id        VARCHAR(64) NOT NULL,
  request_id        VARCHAR(64) NOT NULL,
  session_id        VARCHAR(64),
  source            VARCHAR(32) NOT NULL, -- chat/diagnosis/schedule/report
  provider          VARCHAR(64) NOT NULL,
  model             VARCHAR(128) NOT NULL,
  prompt_tokens     BIGINT NOT NULL,
  completion_tokens BIGINT NOT NULL,
  cache_hit_tokens  BIGINT NOT NULL DEFAULT 0,
  cache_miss_tokens BIGINT NOT NULL DEFAULT 0,
  input_price       NUMERIC(18,8),
  output_price      NUMERIC(18,8),
  cache_price       NUMERIC(18,8),
  amount            NUMERIC(18,8) NOT NULL,
  currency          VARCHAR(8) NOT NULL,
  status            VARCHAR(16) NOT NULL, -- pending/settled/estimated/failed
  idempotency_key   VARCHAR(128) NOT NULL,
  occurred_at       TIMESTAMPTZ NOT NULL,
  created_at        TIMESTAMPTZ NOT NULL DEFAULT now()
);
```

索引：`(user_id, occurred_at)`、`(account_id, occurred_at)`、`(request_id)`、`(idempotency_key)`。

### 8.2 计价

`model_price` 表由 Billing 维护：

```text
provider, model, currency,
input_per_1m, output_per_1m, cache_hit_per_1m,
effective_from, effective_to
```

- 网关记录原始 token 与模型；
- Billing 用价格表计算金额；
- 缓存命中必须单独计价；
- 价格表版本化，历史账单不可被新价格改写。

### 8.3 预扣与结算

```text
BFF 创建 requestId
  → 估算最大成本（prompt 估算 + max_tokens 输出）
  → 创建 reservation，扣减可用额度
  → 调 agent / gateway
  → 网关记录实际 usage
  → Billing 按实际金额结算
  → 释放剩余 reservation
```

规则：

- 余额不足：BFF 直接拒绝，不调 agent；
- 网关还有硬上限，防止绕过 BFF；
- 失败/超时且无 usage：释放预扣；
- 有 usage 但流中断：标记 `estimated/pending`，后续对账；
- 重试必须复用 `request_id`/`idempotency_key`，避免重复扣费；
- 缓存 token 不能按普通输入价重复收费。

### 8.4 配额与公平

- 用户级：日/月 token 上限、余额、并发数；
- 账户级：可拆分用量；
- 模型级：低价/高价模型权限；
- 全局：供应商并发/预算保护；
- 限流：BFF 按用户/IP，Gateway 按租户；
- 长任务（deep/full）单独并发配额，避免一个用户占满。

### 8.5 用户可见

```text
GET /v1/usage?from=&to=
{
  "balance": "12.30",
  "currency": "CNY",
  "period": {"from":"...","to":"..."},
  "promptTokens": 123456,
  "completionTokens": 45678,
  "cacheHitTokens": 80000,
  "amount": "3.20",
  "byModel": [...],
  "bySource": [...]
}
```

---

## 9. 部署形态

### 9.1 推荐：共享多租户 engine

```text
BFF (N 副本)
  ├─ 用户/账户/计费/交易 DB
  ├─ Redis 配额/限流
  └─ 按 accountId 路由到 engine 实例
        ↓
jujin-agent engine (N 副本，无状态计算)
  ├─ 请求级 AccountContext
  ├─ 会话/诊断/记忆/报告落共享 Postgres/对象存储
  ├─ 只读共享行情数据
  └─ 内部端口，仅 BFF 可访问
        ↓
Token Gateway (N 副本)
        ↓
LLM Provider
```

- **不需要每用户一个进程**；engine 是无状态/少状态计算层，水平扩副本；
- 每请求从内部 JWT 解析 accountId，所有运行态 key 带 accountId；
- 会话/运行锁/审批/队列用 Redis/Postgres，SSE 用持久事件流/跨实例 pub-sub；
- 公共行情数据共享只读，不按用户复制；
- 50k 活跃用户由 BFF/engine/gateway 副本 + 共享 Postgres 横向扩展；
- 只有当单租户需要物理隔离（企业客户/合规）才单独部署 sandbox。

### 9.2 可选：高隔离租户 sandbox

仅用于：

- 企业客户要求独立实例/独立数据库；
- 强合规/数据驻留；
- 故障隔离的实验租户。

不作为默认架构，因为每个用户一个 JVM/容器的资源成本高、运维复杂。

### 9.3 数据存储

- Postgres：用户/账户/计费/订单 + 会话/诊断/记忆/usage；
- 共享 schema，`account_id` 列 + 组合索引；
- 大对象/报告/文档正文放对象存储；
- Redis：配额、限流、会话锁、短期运行态；
- 公共行情数据共享只读；
- 备份分开：公共数据可重建，账户数据不可丢。

### 9.4 Freeway Cloud 能力映射

`freeway-cloud` 是基础设施层，不是租户框架。新 engine 可以使用：

| 能力 | 用法 | 注意 |
|---|---|---|
| 注册/发现 | engine 启动自动注册；BFF 按 serviceId 找实例 | 需要 `CloudModule` + 注册后端 |
| 内部 RPC | BFF → engine 的短请求可用 `RemoteCaller` | 聊天/SSE 仍走 HTTP 流，不把长流塞进 unary RPC |
| 上下文 | `InvocationContext` 传 trace/baggage/requestId | 租户身份必须由 JWT 验证，不能只信 baggage |
| 请求作用域 | `Scope.THREAD` / `ScopeBoundary` 承载 `AccountContext` | **不向子线程自动传播**；agent 异步线程要显式传 accountId |
| 健康/就绪 | `/health/live`、`/health/ready` | 注册前就绪门，避免慢启动吃流量 |
| 指标/追踪 | `Metrics`、`Tracer`、`/metrics` | 按 tenant/model/source 打标 |
| 对象存储 | `ObjectStorage` 存文档/报告/导出 | DB 只存元数据 |
| 密钥 | `SecretStore` 存 DB/网关凭据 | 供应商 key 只在 Gateway |
| 事件网格 | `CloudEventBus` 做跨实例通知 | **at-most-once**，不能当账单账本；账单/会话事件要落 DB/流 |

关键：Freeway 能帮你把 engine 做成可注册、可发现、可观测、可弹性扩缩的服务；**请求级租户隔离、会话 key、业务状态边界仍要应用自己写**。

### 9.5 容量与 50k 活跃用户

50k 活跃用户不是 50k 并发事务，按 1–5% 同时在线估算即可；数据库不是第一瓶颈。

- **Postgres**：单主 + 读副本 + PgBouncer；
- **大表分区**：`usage_event`、`session_event`、`message`、`audit_log` 按月分区；
- **写入批量化**：usage event / 事件批量写，避免每 token 一条同步 insert；
- **对象存储**：文档正文、报告、导出物不塞 DB；
- **读副本**：统计/账单/管理查询走副本；
- **Redis**：配额、限流、会话锁、短期运行态；
- **不提前分库/分表**：等单表/单集群出现真实瓶颈再考虑；
- **MySQL 也可行**：选 Postgres 主要因为 JSONB/分区/索引/运维生态，不是因为 50k 撑不住。

预估：

| 指标 | 量级 |
|---|---|
| 50k 活跃用户、5% 同时在线 | 约 2,500 并发会话 |
| 每用户每天 20 次 LLM 调用 | 约 100 万次/天 |
| usage_event | 可按月分区，批量写 |
| 聊天消息 | 按会话/时间索引，冷数据归档 |
| DB 瓶颈 | 通常晚于 LLM 配额/网关并发出现 |

---

## 10. 安全设计

- 公网只暴露 BFF；agent/gateway 仅内网；
- BFF 与 agent/gateway 使用 mTLS + 内部 JWT；
- 用户 JWT 短期 + refresh token；
- 禁止客户端传 accountId/userId 作为授权依据；
- 每个查询校验账户 ownership；
- 文件上传：大小/类型限制、病毒扫描、PDF 解析隔离；
- `web_fetch` 保持 SSRF 防护；
- agent 工具按租户策略启用；高危写工具默认禁用或需 BFF 审批；
- 审计：登录、账户切换、交易、工具写、扣费、删除；
- 日志脱敏：不打印完整 token、手机号、持仓明细；
- 限流：登录、聊天、诊断、上传、支付分别限流；
- 供应商 key 只在 Gateway，定期轮换。

---

## 11. 可靠性与可观测性

- SSE 断线重连使用 `Last-Event-ID`/seq；
- agent 崩溃：BFF 返回明确失败，可重试；requestId 幂等；
- Token Gateway 故障：fail closed（明确报错），不把供应商 key 下发；
- usage 对账：每日比对 provider 账单与 usage_event；
- 指标：每租户请求数、token、成本、延迟、错误率、配额拒绝；
- 追踪：`requestId` 贯穿 BFF → agent → gateway → provider；
- 告警：单租户成本突增、配额绕过、跨租户 403、gateway 错误率。

---

## 12. 迁移计划

### Phase 0：决策（1 周）

- 确认共享 engine + 共享 Postgres 为默认拓扑；企业独立 sandbox 只作为可选隔离；
- 确定计费模式：预付费钱包/订阅/两者；
- 确定 BYOK 还是平台 key（建议平台 key + 网关）；
- 确定自选/画像的所有权（建议 BFF）。

### Phase 1：BFF 与身份（2–4 周）

- 新 BFF 服务；
- 用户/账户表、登录、JWT；
- 手机 App 只接 BFF；
- 账户 ownership 校验；
- 验收：两个用户并发访问不能互读账户。

### Phase 2：内部 agent API + 请求级租户上下文（3–5 周）

- jujin-agent 内部 API；
- 内部 JWT 校验；
- 请求级 `AccountContext`，移除服务端 `current` 依赖；
- 会话/运行态 key 加 accountId；
- 关闭公网 agent API；
- 验收：A/B 租户同时聊天，事件流/会话/审批不串。

### Phase 3：Token Gateway + usage ledger（2–4 周）

- 网关、租户 token、模型白名单；
- usage event 落库；
- 预扣/结算/配额；
- 用户用量查询；
- 验收：每次 LLM 调用可归因到 user/account/request。

### Phase 4：计费与支付（2–4 周）

- 钱包/套餐/价格表；
- 支付渠道、回调、发票/退款；
- 对账任务；
- 验收：充值、扣费、余额不足、退款、重复回调幂等。

### Phase 5：业务状态与交易边界（2–4 周）

- BFF 提供画像/自选/持仓快照；
- agent 业务写工具关闭/代理；
- 虚拟组合退出生产；
- 真实交易接 OMS/券商（单独项目）；
- 验收：agent 不能直接改真实持仓/下单。

### Phase 6：扩展（持续）

- 共享 engine 副本扩展与灰度；
- Postgres 分区/读副本/连接池；
- 分布式调度与队列；
- 多区域/容灾；
- 合规与数据授权。

---

## 13. 当前代码需要改的关键点

1. `AccountStore.current`：共享 engine 必须改请求级；sandbox 仅作为企业隔离方案。
2. `Sessions.main()`：不再作为全局固定会话；使用 UUID 或 `(accountId, sessionId)`。
3. `TurnRunner.running`、`AsyncTurns.running`、`ApprovalGrants`、`SessionStore.live`、`TurnQueue`/`SteerMailbox`：key 加 accountId。
4. `WatchlistStore`、`PortfolioService`、`ScheduleRunner`：改为显式 accountId；生产交易状态以 BFF 为准。
5. `LLM_API_KEY`：移到 Token Gateway；agent 配 `LLM_BASE_URL` 指向网关。
6. `LlmUsageTracker`：仅保留本地调试指标，不作为账单；账单以 Gateway usage_event 为准。
7. `/api/metrics/llm`：加内部鉴权或移除公网暴露。
8. `ProfileHandlers`/`LedgerHandlers`/`PmHandlers` 等接受 `account/userId` query 的接口：必须由认证上下文覆盖，禁止客户端指定。
9. `portfolio_risk`/`PortfolioService.execute`：真实交易场景下线或改为只读 BFF 快照。
10. `ScheduleLoop`/`ScheduleRunner`：按租户调度，不在全局当前账户下执行。
11. `SessionStore` 的 JSONL、`AccountDatabases` 的每账户 SQLite：共享 engine 下改为 Postgres/对象存储适配器；保留本地实现给单机版。
12. `AgentMemoryStore`/`DiagnosisStore`：保留 accountId 语义，但底层从本地文件迁到共享库；不要复制一份“云版业务逻辑”。
13. `LlmGateFilter`：只负责“LLM 是否配置”，不能替代内部认证；新 engine 增加内部 JWT/mTLS 过滤器。

---

## 14. 测试与验收

### 隔离测试

- 两个用户并发请求不同账户，检查 DB/文件/会话/SSE 无交叉；
- 相同 session 名称在不同账户下不冲突；
- 越权 accountId 返回 403；
- 删除账户后 agent 工作区不可再读。

### 计费测试

- 预扣 → 成功结算；
- 失败/超时释放；
- provider 无 usage 的估算与对账；
- 重复 requestId 不重复扣费；
- 余额不足/配额耗尽在调用前拒绝；
- 缓存 token 价格正确。

### 契约测试

- 内部 JWT 过期/错误 aud/错误 account → 401/403；
- BFF 不接受客户端 accountId；
- Gateway 只允许白名单模型；
- SSE 断线重连 after/seq 正确。

### 故障测试

- agent 崩溃/重启；
- gateway 超时/限流；
- provider 429/5xx；
- 流中断后 usage 对账；
- 长诊断/定时任务不阻塞其他租户。

---

## 15. 风险与开放问题

- **共享 engine 的隔离与公平**：不是数据库问题，而是请求级 AccountContext、会话/运行锁、每租户并发配额；企业独立 sandbox 只用于强隔离客户。
- **数据删除**：BFF 删除用户后，必须清理 agent 私有数据、对象存储、缓存、日志。
- **行情数据授权**：SaaS 分发需要商用授权，不能默认当前数据源可转售。
- **投顾合规**：AI 个股建议可能涉及投顾资质、适当性、风险揭示与留痕。
- **支付渠道**：iOS 数字内容可能要求 Apple IAP；需与订阅/充值方案一起设计。
- **定价**：按 token 收费需要明确模型价格、缓存折扣、失败/重试规则。
- **BYOK**：如果允许用户自带 key，token 计费模式不成立；建议平台 key + 网关，或明确 BYOK 不收 token 费。
- **多账户/多人共享**：一个账户多人协作时，需要角色权限和审计，当前 account 模型不够。

---

## 16. 最小可上线范围（建议）

第一版只做：

- BFF 登录/账户；
- 共享多租户 jujin-agent engine；
- 聊天 + light 诊断 + 报告；
- Token Gateway 计量；
- 预付费余额/套餐；
- 共享 Postgres 单主 + 副本，不做分库；
- 不做真实交易，只做分析；
- 不做 BYOK。

这样可以在共享多租户 engine 上先验证用户、隔离、计费和内容价值；真实交易、券商 OMS、复杂合规后续再接。
