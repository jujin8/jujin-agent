# 客户端 Host Profile 契约（草案）

> 状态：**local / BFF `/meta` 与 SSE 契约已实现**。WebUI 保持 local-only；
> cloud 仅作为后台 server，不托管 WebUI/静态站点。客户端兼容层（动态 apiBase、
> Bearer、fetch-stream SSE）保留，但不再扩展 cloud 侧 UI 交付。
>
> 适用范围：`jujin-webui`（Web）、`jujin-local/local-cli`（TUI），以及未来
> 的 App / 脚本客户端。协议：HTTP/JSON。

## 1. 背景与边界

local 和 cloud 在架构上都是 **API 宿主**，不拥有 UI：

```text
local:  local-http(/api)     ← Web / TUI / 脚本
cloud:  BFF(/bff/v1)        ← Web / App / 脚本
```

两者的差异不在“谁拥有客户端”，而在 **部署与访问方式**：

| 维度 | local | cloud |
|---|---|---|
| API 前缀 | `/api` | `/bff/v1` |
| 鉴权 | 无（loopback 同源） | 登录 + `Authorization: Bearer` |
| SSE 鉴权 | 无 | 需要 Bearer（`EventSource` 不能带头） |
| 能力集 | 全集（含回测/批量/Setup） | 子集（不含回测/量化写入等） |
| 账户 | 单账户 | 多用户 + 钱包/账单 |

本契约只描述这些差异，目标是：

1. 客户端不硬编码 `/api`、不各自维护一份“host 配置”；
2. Web 与 TUI 使用同一套 **HostProfile 语义**，但各自实现传输；
3. 新增客户端（App、脚本）直接复用同一契约。

**不负责**：服务发现、OpenAPI 替代、权限模型、跨语言共享库。

## 2. 设计原则

1. **契约共享，实现分开**：Web（TypeScript）与 TUI（Java）共用同一份
   HostProfile 模型和状态机语义，不共享运行时代码。
2. **服务端下发**：`apiBase`、能力集、鉴权方式由宿主通过 `/meta` 下发，
   不在客户端写死；客户端只保留“连不上时的安全默认值”。
3. **能力是提示，不是授权**：客户端用 `capabilities` 隐藏入口；
   服务端仍必须对未暴露的路由返回 404/403。
4. **默认零敏感信息**：`/meta` 不需要登录，不返回密钥、token、用户身份或内部地址。
5. **渐进兼容**：新增可选字段不升 `schemaVersion`；未知字段/未知能力忽略。

## 3. 发现端点

### `GET /meta`

- 位置：**源站根路径**，不是 `/api/meta` 或 `/bff/v1/meta`；
- 鉴权：无；
- 响应：`application/json`；
- 缓存：`Cache-Control: no-store`（能力集随部署变化，客户端在进程/页面生命周期内
  缓存即可）；
- 依赖：不得查数据库、不得调 LLM；`/meta` 失败不能影响 `/healthz`。

部署要求：

- local：由 local HTTP 服务在根路径注册（与 `/healthz` 同级）；
- cloud：由 BFF 提供 `/meta`，Nginx 增加 `location = /meta { proxy_pass http://jujin_bff; }`；
- 历史兼容别名 `/api/meta` / `/bff/v1/meta` 可选，不作为规范入口。

客户端启动顺序：

```text
GET /meta
  → 得到 apiBase / auth / sse / capabilities
  → 拼业务请求 URL
  → 需要登录时进入登录流程
  → 订阅 SSE
```

## 4. HostProfile Schema

所有路径均为 **源站绝对路径**，以 `/` 开头，不含 query：

```json
{
  "schemaVersion": 1,
  "host": "local | cloud",
  "apiBase": "/api | /bff/v1",
  "auth": {
    "mode": "none | bearer",
    "login": "/bff/v1/auth/login",
    "refresh": "/bff/v1/auth/refresh",
    "logout": "/bff/v1/auth/logout",
    "me": "/bff/v1/auth/me"
  },
  "sse": {
    "events": "/api/sessions/{id}/events",
    "auth": "none | bearer"
  },
  "capabilities": ["chat", "diagnosis"],
  "limits": {
    "maxDiagnosisCodes": 5
  },
  "server": {
    "version": "0.2.1"
  }
}
```

### 字段说明

| 字段 | 必填 | 说明 |
|---|---|---|
| `schemaVersion` | 是 | 整数；破坏性变更才递增 |
| `host` | 是 | `local` / `cloud`；未知值按“不支持写入”的安全模式处理 |
| `apiBase` | 是 | 业务 API 前缀，无尾斜杠；客户端按 `apiBase + "/" + path` 拼接 |
| `auth` | 是 | `mode=none` 时其余字段可省略；`mode=bearer` 时必须给 `login` |
| `auth.login` | 条件 | 登录端点，无鉴权 |
| `auth.refresh` | 条件 | 刷新端点，无鉴权 |
| `auth.logout` | 条件 | 登出端点，需 Bearer |
| `auth.me` | 条件 | 当前用户信息，需 Bearer |
| `sse.events` | 是 | 会话事件流路径模板，`{id}` 由客户端 URL 编码后替换 |
| `sse.auth` | 是 | 该 SSE 连接是否需要与业务 API 相同的 Bearer |
| `capabilities` | 是 | 稳定能力名数组；空数组表示明确不支持任何可选能力 |
| `limits` | 否 | 客户端提示用；服务端仍是最终校验方 |
| `server.version` | 否 | 展示/诊断用，不参与兼容判断 |

### 路径约定

- `apiBase`、`auth.*`、`sse.events` 都是**源站绝对路径**；
- 客户端不得把 `apiBase` 再拼到 `auth.*` / `sse.events` 上；
- 业务请求路径（如 `quote/600519`）才拼到 `apiBase` 后面；
- 模板占位符只允许 `{name}`，客户端负责 URL 编码。

## 5. 示例

### 5.1 local

```json
{
  "schemaVersion": 1,
  "host": "local",
  "apiBase": "/api",
  "auth": { "mode": "none" },
  "sse": {
    "events": "/api/sessions/{id}/events",
    "auth": "none"
  },
  "capabilities": [
    "chat",
    "diagnosis",
    "backtest",
    "batch",
    "quant",
    "data",
    "data_backfill",
    "setup",
    "reports",
    "sectors",
    "watchlist",
    "portfolio",
    "portfolio_trade",
    "scheduler",
    "memory",
    "profile",
    "metrics",
    "content_index",
    "site_recipes"
  ],
  "limits": { "maxDiagnosisCodes": 5 },
  "server": { "version": "0.2.1" }
}
```

### 5.2 cloud

```json
{
  "schemaVersion": 1,
  "host": "cloud",
  "apiBase": "/bff/v1",
  "auth": {
    "mode": "bearer",
    "login": "/bff/v1/auth/login",
    "refresh": "/bff/v1/auth/refresh",
    "logout": "/bff/v1/auth/logout",
    "me": "/bff/v1/auth/me"
  },
  "sse": {
    "events": "/bff/v1/sessions/{id}/events",
    "auth": "bearer"
  },
  "capabilities": [
    "chat",
    "diagnosis",
    "data",
    "reports",
    "sectors",
    "watchlist",
    "portfolio",
    "scheduler",
    "memory",
    "profile",
    "metrics",
    "content_index",
    "wallet",
    "billing"
  ],
  "limits": { "maxDiagnosisCodes": 5 },
  "server": { "version": "0.2.1" }
}
```

> cloud 的 `capabilities` 是部署示例，不是固定清单；以 BFF 实际暴露的路由为准。

## 6. 能力名词表（v1）

能力名是产品级语义，不是路由名。客户端只判断“是否展示/允许入口”，
不据此推断具体端点。

| 能力 | 含义 | local | cloud（示例） |
|---|---|---|---|
| `chat` | 对话、会话事件流 | 是 | 是 |
| `diagnosis` | 诊断与分析历史 | 是 | 是 |
| `backtest` | 回测提交/结果 | 是 | 否 |
| `batch` | 批量评分/批量诊断 | 是 | 视部署 |
| `quant` | 量化选股/预计算 | 是 | 否 |
| `data` | 行情/数据覆盖查询 | 是 | 是 |
| `data_backfill` | 后台回填触发 | 是 | 否 |
| `setup` | 首启/模型设置向导 | 是 | 否 |
| `reports` | 报告生成/存档/读取 | 是 | 是 |
| `sectors` | 板块分析 | 是 | 是 |
| `watchlist` | 自选/预警 | 是 | 是 |
| `portfolio` | 组合读取/分析 | 是 | 是 |
| `portfolio_trade` | 组合交易写入 | 是 | 否 |
| `scheduler` | 定时任务 | 是 | 是 |
| `memory` | 长期记忆 | 是 | 是 |
| `profile` | 投资画像 | 是 | 是 |
| `metrics` | 运行监控 | 是 | 是 |
| `content_index` | 内容索引修复 | 是 | 是 |
| `site_recipes` | 站点配方 | 是 | 否（仅内置） |
| `wallet` | 钱包/充值 | 否 | 是 |
| `billing` | 账单/退款 | 否 | 是 |

规则：

- 未知能力名 → 视为不支持；
- 客户端不得因为“服务端没返回 403”就认为某能力可用；
- 能力增减不要求升 `schemaVersion`，但删除能力应至少保留一个发布周期，
  客户端必须能处理对应路由的 404/403。

## 7. 客户端适配语义

### 7.1 语言无关接口

```text
interface HostProfile {
  apiBase: string
  authMode: "none" | "bearer"
  supports(capability: string): boolean
  apiUrl(path: string): string              // apiBase + "/" + path
  sseUrl(sessionId: string): string         // 替换 sse.events 的 {id}
  authHeaders(): Map<string,string>         // none: {}; bearer: Authorization
}
```

### 7.2 Web（TypeScript）

- `src/api/client.ts` 现在硬编码 `/api`；改造后由 profile 提供 `apiBase`。
- `auth.mode=none`：保持同源请求，不带 Authorization。
- `auth.mode=bearer`：登录页 + token 存储；401 时刷新一次，失败回登录。
- `sse.auth=bearer`：`EventSource` 不能设置 Authorization，必须改用
  `fetch` + `text/event-stream` 解析；`sse.auth=none` 可继续用 `EventSource`。
- 路由与菜单按 `supports()` 隐藏 local-only 页面（回测/批量/Setup/数据回填等）。

### 7.3 TUI（Java）

- `TuiMain` 已经是独立 HTTP 客户端；`--base` / `TUI_API_URL` 决定源站地址。
- 启动时 `GET {base}/meta`，得到 `apiBase`、能力集与鉴权方式。
- `bearer` 模式需要 `/login` 命令或配置 token；`HttpClient` 可以直接带
  `Authorization`，SSE 不需要 fetch 兼容层。
- 按 `supports()` 隐藏 `/backtest`、`/setup` 等本地命令；未知能力按不支持处理。

### 7.4 当前实现对照

| 位置 | 现状 | 改造点 |
|---|---|---|
| `jujin-webui/src/api/client.ts` | `apiUrl()` 硬编码 `/api` | 由 profile 提供 `apiBase` |
| `jujin-webui/src/composables/useSessionStream.ts` | `EventSource` 直连 `/api/...` | 按 `sse.auth` 选择 EventSource 或 fetch-stream |
| `jujin-webui/src/stores/diagnosis.ts` | 诊断流 `EventSource` | 按 `sse.auth` 选择 EventSource 或 `api.stream` fetch-stream（cloud 带 Bearer） |
| `jujin-webui/src/stores/notification.ts` | 全局通知流 `EventSource` | 按 `sse.auth` 选择 EventSource 或 `api.stream` fetch-stream；`/api/events/stream` 经 `apiUrl` 映射到 cloud `/bff/v1/events/stream` |
| `jujin-local/local-cli/.../TuiMain.java` | HTTP 客户端，默认 `/api` | 启动时读取 `/meta`，按 profile 拼路径 |
| `jujin-bff/.../BffApplication.java` | `/bff/v1/` + Bearer | 新增公共 `/meta` |
| `deploy/nginx/jujin.conf` | 静态 SPA + `/v1/` 代理 | 增加 `/meta` 路由；核对 `/v1/` 与 BFF `/bff/v1/` 前缀 |

## 8. 鉴权与 SSE

### `auth.mode = none`

- 适用于 local loopback；
- 不需要登录 UI/命令；
- 401/403 是错误，不触发登录流程。

### `auth.mode = bearer`

- `login` / `refresh` 无鉴权；`logout` / `me` 需 Bearer；
- 业务 API 与 `sse.auth=bearer` 的 SSE 连接都带 `Authorization: Bearer <token>`；
- 401：刷新一次后重试原请求；刷新失败清除 token 并进入登录；
- 403：不刷新，按“无权限/能力未开放”处理；
- token 不放在 URL；v1 不引入 SSE 专用 token。

### SSE 传输选择

服务端只声明 `sse.auth`，不规定客户端实现：

| 客户端 | `sse.auth=none` | `sse.auth=bearer` |
|---|---|---|
| Web | `EventSource` | `fetch` 流式解析（或未来 BFF 支持短时 stream token） |
| TUI | `HttpClient` | `HttpClient` + Authorization |
| App | 原生 SSE 库 | 原生 SSE 库 + Authorization |

## 9. 失败与回退

### `/meta` 不可达

- local 客户端：可回退到内置 local 默认值（`/api`、`auth=none`、local 能力集），
  但必须在界面/终端提示“未读取到宿主配置”，并在业务请求失败时明确报网络错误；
- cloud 客户端：**不得猜测**；显示“无法连接服务/稍后重试”，不默认成 local；
- 构建期配置（如 `VITE_HOST`）只能提供源站地址，不能替代能力集与鉴权方式。

### 字段缺失/未知

| 情况 | 处理 |
|---|---|
| `schemaVersion` 高于客户端支持 | 只使用已知字段；未知字段忽略；写操作前要求用户确认或禁用 |
| `host` 未知 | 按只读安全模式；不展示写入口 |
| `capabilities` 缺失 | 视为未知，不默认全开 |
| `capabilities` 为空数组 | 明确不支持可选能力 |
| `auth.mode=bearer` 但缺 `login` | 视为配置错误，提示联系管理员/检查部署 |

### 缓存

- 页面/进程生命周期内缓存，不做持久化；
- 登录/登出、切换账户、收到 401/403 且疑似能力变化时重新拉取；
- 不因为 `/meta` 成功就跳过业务请求的 404/403 处理。

## 10. 版本与兼容

- `schemaVersion` 为整数；新增可选字段不升版本，破坏性变更才升；
- 客户端必须忽略未知字段；
- 能力名是稳定字符串；新增能力不升版本，删除能力按“客户端需处理 404/403”处理；
- 服务端不得要求客户端识别所有能力；未知能力一律按不支持。

## 11. 安全约束

1. `/meta` 公开、无鉴权，但**不得**包含密钥、token、用户身份、内部地址、
   数据库连接、未公开的管理路由。
2. `capabilities` 只用于 UI 裁剪；服务端必须独立执行鉴权与路由存在性检查。
3. 客户端不得把 `/meta` 返回的路径当作可信输入直接拼接外部 URL；
   只允许同源相对路径。
4. 不返回 `server` 的构建主机名、commit 以外的敏感信息。
5. cloud 的多租户信息、钱包余额、账单明细不得进入 `/meta`。

## 12. 测试与验收

### 契约测试

- `contracts/host-profile.schema.json`（后续新增）校验 local / cloud 两份 golden 响应；
- 断言所有路径以 `/` 开头、`apiBase` 无尾斜杠；
- 断言 `auth.mode=bearer` 时 `login`/`refresh` 存在；
- 断言 `/meta` 不含敏感键（`token`、`secret`、`password`、`key` 等）。

### 客户端测试

- Web：
  - fake profile（local/cloud）下 `apiUrl`、`sseUrl`、`supports` 正确；
  - 401 → refresh 一次 → 重试；refresh 失败 → 登录；
  - `sse.auth=bearer` 时走 fetch-stream，不走 EventSource。
- TUI：
  - `/meta` 成功/失败/未知 host；
  - bearer 模式下请求带 Authorization；
  - 能力裁剪隐藏命令。

### 端到端

- local：Web 与 TUI 均从 `/meta` 启动，功能与当前一致；
- cloud：只读页面（首页/行情/板块/报告/诊断历史）可用；回测/批量/Setup
  入口不出现；未登录访问业务 API 返回 401 并进入登录。

## 13. 实施顺序（未来）

1. 本文 + `contracts/host-profile.schema.json` + local/cloud golden 示例；
2. local 根路径 `/meta`（local-app/local-http）+ 路由测试；
3. BFF 根路径 `/meta` + Nginx `location = /meta`；
4. Web 适配：`apiBase` → auth → SSE → 能力裁剪；
5. TUI 适配：`/meta` → auth → 能力裁剪；
6. 契约测试、客户端单测、双宿主 smoke。

## 14. 非目标

- 不做服务发现、注册中心或动态路由；
- 不替代 OpenAPI（业务契约仍以 `docs/openapi.json` 为准）；
- 不做权限模型（capabilities 不是 ACL）；
- 不新增跨语言共享库；
- 不要求 local-only 阶段立即实现；当前 local 的 TUI/Web 可继续直接使用 `/api`。

## 15. 当前状态

- 本文件是草案；代码中尚无 `/meta`。
- 现有 local 只用 `/api`，cloud 只用 `/bff/v1`；`/api/setup/status` 是 local-only
  的用户/模型配置状态，**不是** host profile，云端的 host 信息不要复用它。
- 落地前先确认部署前缀：`deploy/nginx/jujin.conf` 当前代理 `/v1/`，而 BFF 对外
  前缀是 `/bff/v1/`，两者必须在接入 cloud UI 前对齐。
