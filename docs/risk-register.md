# 剩余风险清单

> 最后核对：2026-12-16。记录当前仍未收口的已知风险、边界、阻塞原因和解除条件。
> 收口后从本表移除并记入 [`CHANGELOG.md`](../CHANGELOG.md)；外部条件满足或产品决定变化时
> 同步更新 [`remaining-closeout-2026-12-11.md`](remaining-closeout-2026-12-11.md)。

## 当前总览

- **内部代码可推进风险：0 项**。此前的支付、租约、云端 SSE、存储分页、API 契约、错误 envelope 等
  内部项均已修复并移入文末「已收口」。
- **未收口剩余风险：8 项**，全部依赖外部资源、时间或产品决定：
  - 外部资源阻塞 **4 项**：`PAY-4`、`OPS-1`、`OPS-2`、`OPS-3`；
  - 等待 / 暂缓 **4 项**：`WAIT-1`、`WAIT-2`、`WAIT-3`、`WAIT-4`。
- **已确认边界 / 策略：7 项**：`PAY-1`、`CLD-1`、`CLD-2`、`CLD-4`、`CLD-5`、`CLD-6`、`CLD-9`，
  不作为剩余风险追踪，但保留判定依据和重新评估触发条件。

## 优先级说明

- **P0/P1（外部）**：资金、生产可用性或数据安全的外部前置条件；
- **P2**：需要环境复测或行为批准的性能项；
- **P3**：等待真实数据/时间，或已明确暂不做决策。

## 外部资源阻塞

### 支付 / 退款

| 编号 | 风险项 | 级别 | 当前状态 / 已有防护 | 边界与阻塞原因 | 解除条件 / 下一步 |
|---|---|---|---|---|---|
| PAY-4 | 真实支付宝/微信账号联调未完成 | P0（外部） | 本地签名桩、金额/渠道身份校验、回调重放保护、退款状态机与重发/归档逻辑均已覆盖；剩余是外部账号与公网回调条件 | 阻塞原因：缺少真实沙箱/商户凭据、公网 HTTPS 回调地址、测试付款人；属于用户明确的「真实支付账号/渠道资源凭证」边界，代码侧不能替代 | 凭据和回调条件到位后，按 [`payment-real-account-integration.md`](payment-real-account-integration.md) 完成支付、退款、重复通知和失败路径 |

### 生产验收 / 运维

| 编号 | 风险项 | 级别 | 当前状态 / 已有防护 | 边界与阻塞原因 | 解除条件 / 下一步 |
|---|---|---|---|---|---|
| OPS-1 | 真实公网 Nginx/TLS/SSE 未验收 | P1（外部） | 本机生产配置、HTTP/2、TLS1.2/1.3、聊天/events SSE 已通过；`deploy/nginx/jujin.conf` 为本机配置真源 | 阻塞原因：缺真实域名、证书链、CDN/WAF、真实 Cloud/Agent 与生产 PG；本机只能验证配置和本机链路，无法替代公网入口 | 公网域名/证书与部署环境就绪后执行 `smoke-nginx.sh` 及真实链路验收 |
| OPS-2 | 有效企业 Webhook 成功投递未验收 | P1（外部） | 通用 HTTPS/HMAC、三家无效 token 的真实 200+errcode 失败判定已验证；失败 detail 已脱敏 | 阻塞原因：缺企业微信/钉钉/飞书的有效 token 等外部凭据；仓库内不能用真实凭据验收 | 有效企业凭据到位后逐家验证成功投递、限流、签名和重试 |
| OPS-3 | 旧 0.1.x 数据尚未离线迁移演练 | P0（外部） | 运行时自动迁移已删除，代码侧关闭；旧数据需离线迁移后启动当前版本 | 阻塞原因：需要生产备份、离线迁移环境和运维演练窗口；不能在仓库内用真实生产数据演练 | 生产备份 + 离线迁移演练完成后回填演练证据并关闭 |

## 等待 / 暂缓项

| 编号 | 事项 | 级别 | 当前状态 / 已有防护 | 边界与阻塞原因 | 触发条件 / 下一步 |
|---|---|---|---|---|---|
| WAIT-1 | Cloud full 诊断性能 | P2 | 功能可用，历史 546–649s；见 [`cloud-diagnosis-performance-baseline-2026-12-11.md`](cloud-diagnosis-performance-baseline-2026-12-11.md) | 阻塞原因：需目标环境复测 3 次并对轮次/模型/并行策略做行为批准；不是功能缺陷，当前不做无依据代码改动 | 环境具备且行为批准后复测并调整性能门槛 |
| WAIT-2 | 真实长会话语料 / 上下文压缩评测 | P3 | 当前 3/12 条长会话；已跑 P0 18/18、P1 Qwen4 9/9 | 阻塞原因：需要真实使用积累 ≥12 条长会话，不能伪造语料；当前样本未到统计触发线 | 达到 12 条触发线后运行 `scripts/check-real-corpus.sh` 导出/人工确认 facts 并统计复测 |
| WAIT-3 | 准确率基线 | P3 | 等待结果到期（约 2027-05-02）；到期前不报 0/35 提前基线 | 阻塞原因：决策账本结果需要持有期到期，属于时间条件而非代码缺口 | 到期后用 `decision_ledger` 计算方向/超额/校准 |
| WAIT-4 | q2 涨跌停建模 | P3 | 按此前决定不建模：前收盘缺失/≤0 时 `isLimitUp/isLimitDown` 返回 false，`hasVolume` 无数据也放行 | 产品决定边界：停牌复牌等极端场景可能绕过涨跌停判断，但当前明确不建模，不引入额外数据依赖 | 仅在产品决定建模时补数据依赖与回测口径 |

## 已确认边界 / 策略（不作为剩余风险）

| 编号 | 事项 | 边界性质 | 处置结论 / 依据 | 重新评估触发条件 |
|---|---|---|---|---|
| PAY-1 | 支付宝回调缺少 `timestamp`/`notify_time` 直接 401 | 支付安全策略 | 既定防重放策略：缺失/非法/超容差统一 401 `REPLAY_REJECTED`，不自动放宽验签窗口 | 若渠道存在无法带时间戳的旧格式通知，人工核对渠道记录后评估兼容方案 |
| CLD-1 | CloudRunner 只注册 diagnosis handler | 能力边界，非缺陷 | precompute / 回测 / 批量评分 / data-backfill 当前只在 local 执行；cloud 无对应 handler/路由，不宣称已支持 | 产品需要 cloud 执行这些任务时，另立需求补 handler、路由、版本化公共数据面与端到端验证 |
| CLD-2 | 无 RBAC | 开发阶段安全/部署边界 | 运维端点靠 BFF 白名单 deny-by-default + 私网直连 Agent + 内部 JWT 保护；云上安全加固由部署运维负责 | 需要多角色运维权限时补角色权限模型 |
| CLD-4 | SSE 全局事件投给所有登录用户 | 产品语义边界 | 采集进度、回测/预计算进度事件不含账户数据；账户内事件按账户过滤且不再输出 `accountId` | 事件若需携带账户敏感信息，改为按账户过滤后再投递 |
| CLD-5 | BFF 请求体上限为进程级配置 | 部署配置边界 | `BFF_MAX_REQUEST_BYTES`（默认 1 MiB，部署环境变量/系统属性，修改需重启；非法 `Content-Length` 按实际读取 `limit+1` 判定，超限 413） | 需要按路由/账户动态上限时再迁移运行期配置 |
| CLD-6 | BFF SSE tap 对非法 UTF-8 做替换字符、不阻断流 | 已接受行为 | 增量解码保证跨 chunk 中文/emoji 正确；非法字节替换为 U+FFFD 且不阻断后续 `turn_end` 解析；`BffStreamTapTest` 已覆盖 | 若需要审计非法帧，另加计数/日志而非中断流 |
| CLD-9 | 部分动作回执保留业务 `error`/`reason` 字段 | API 约定边界 | 队列恢复/审批拒绝/对话忙等动作回执是业务结果结构，不是 HTTP 错误体；手写错误响应已统一补 `code` | 若前端需要统一消费，在客户端按动作类型解析，不改变后端回执语义 |

## 本轮已收口（2026-12-15 / 2026-12-16）

以下风险已修复并记录于 [`CHANGELOG.md`](../CHANGELOG.md)，不再作为现存条目追踪：

- 退款崩溃窗口：支付宝退款回查、微信查无单/状态归一；
- PAY-2 退款查无单重发：宽限期后用原 `refundRef`/金额/原始原因自动重发，结果未知保持 `REFUNDING`，仅渠道明确失败回退钱包，累计 `reissueAttempts`（`V11` 迁移）；
- PAY-3 回调事件永久去重：超期 `PROCESSED` 行不物理丢弃而原子移入 `bff_payment_event_archive`（`V12`），`claim` 同时检查归档表，极晚重试永久按已处理返回；
- RUN-1 失租终态原子性：`RunLease(ownerId, attempt)` fencing token + `PostgresRunStore.finishGuarded` 单条 SQL 原子校验队列租约，旧 worker 在 `abandoned` 检查后失租也无法写共享终态；
- RUN-2 队列租约 fencing：`PostgresRunJobQueue.heartbeat/complete/fail/retry` 统一接收 `RunLease` 并校验 `lease_owner + attempts + lease_until`，同 worker 重领后旧 attempt 的续约/终态/重试全部失效；`CloudJobRunner` 使用同一 `taskLease` 贯通领域终态与队列操作；
- CLD-3 云端通知 SSE：`notification.ts` 在 `sse.auth=bearer` 时改用 `api.stream` fetch + ReadableStream（带 Authorization 与 401 刷新），支持断线退避重连与登出中断；`App.vue` 登录后同时建立本地/云端通知流；
- CLD-7 对象存储分页：cloud S3/Postgres 已走服务端四参；local `FileObjectStorage` 四参改为有界堆扫描 + 分页（不再先收集全 bucket 再切片），`InMemoryObjectStorage` 四参直接过滤/排序/分页；二参保留兼容语义；
- CLD-8 cloud API 契约全量建模：`gen-cloud-contract.py` 从 local OpenAPI 复用同 handler 的 101 条操作组件（含请求体/参数/响应），cloud-only 3 条单独定义；`check-contracts.py` 禁止成功响应退回裸 `object`；
- 支付回调 claim 所有权 token 与 `V10` 迁移；
- `watch:review` SSE 输出 `accountId` 泄漏；
- cloud 对象存储四参分页与 S3 服务端翻页；
- 手写错误响应 `code` 补齐与 local `ErrorText` 契约同步；
- local OpenAPI 生成脚本与 `skipFrontend` 文档修正；
- `PostgresJobStore` CAS 保存重试上限调整（消除并发测试偶发超限）。
