# 剩余风险清单

> 最后更新：2026-12-16。记录当前仍未收口的已知风险、已有防护和下一步触发条件。
> 收口后从本表移除并记入 [`CHANGELOG.md`](../CHANGELOG.md)；外部条件满足或产品决定变化时
> 同步更新 [`remaining-closeout-2026-12-11.md`](remaining-closeout-2026-12-11.md)。

## 优先级说明

- **P1**：资金/生产正确性残留，当前有防护但未彻底消除；
- **P2**：工程一致性、安全边界或契约收口；
- **P3**：等待数据/环境/行为批准，或已明确暂不做的方向。

## 支付 / 退款

| 编号 | 风险项 | 级别 | 当前状态 / 防护 | 下一步 / 触发条件 |
|---|---|---|---|---|
| PAY-4 | 真实支付宝/微信账号联调未完成 | P0（外部） | 本地签名桩与金额/渠道身份校验已覆盖；缺少真实商户与公网回调条件 | 沙箱/商户凭据、公网 HTTPS 回调、测试付款人到位后按 [`payment-real-account-integration.md`](payment-real-account-integration.md) 执行 |

## Cloud / 运维 / 安全边界

| 编号 | 风险项 | 级别 | 当前状态 / 防护 | 下一步 / 触发条件 |
|---|---|---|---|---|
| OPS-1 | 真实公网 Nginx/TLS/SSE 未验收 | P1（外部） | 本机生产配置、HTTP/2、TLS1.2/1.3、聊天/events SSE 已通过 | 真实域名/证书链、CDN/WAF、真实 Cloud/Agent 与生产 PG 到位后验收 |
| OPS-2 | 有效企业 Webhook 成功投递未验收 | P1（外部） | 通用 HTTPS/HMAC 与三家无效 token 真实错误判定已验证 | 企业微信/钉钉/飞书有效 token 逐家验证成功投递、限流与签名 |
| OPS-3 | 旧 0.1.x 数据尚未离线迁移演练 | P0（外部） | 运行时自动迁移已删除，代码侧已关闭；旧数据需离线迁移后再启动当前版本 | 生产备份 + 离线迁移演练完成后回填证据 |

## 已确认边界 / 策略（不作为剩余风险）

| 编号 | 事项 | 处置结论 |
|---|---|---|
| PAY-1 | 支付宝回调缺少 `timestamp`/`notify_time` 直接 401 | 既定防重放策略：缺失/非法/超容差统一 401 `REPLAY_REJECTED`，不自动放宽验签窗口；旧格式通知需人工核对渠道记录 |
| CLD-1 | CloudRunner 只注册 diagnosis handler | 能力边界而非缺陷：precompute/回测/批量评分/data-backfill 当前只在 local 执行；若产品启用 cloud 执行，另立需求补 handler/路由/版本化数据面与端到端验证 |
| CLD-2 | 无 RBAC | 开发阶段安全边界由部署运维负责：运维端点靠 BFF 白名单 deny-by-default + 私网直连 + 内部 JWT 保护；需要多角色权限时另立权限模型需求 |
| CLD-4 | SSE 全局事件投给所有登录用户 | 现有产品语义：采集/回测/预计算进度不含账户数据；账户内事件按账户过滤且不输出 `accountId`；未来若含账户敏感信息再改为按账户投递 |
| CLD-5 | BFF 请求体上限为进程级配置 | 部署配置项 `BFF_MAX_REQUEST_BYTES`（默认 1 MiB，持久化部署配置修改后重启生效）；非法 `Content-Length` 按实际读取 `limit+1` 判定，超限 413 |
| CLD-6 | BFF SSE tap 对非法 UTF-8 做替换字符、不阻断流 | 已接受行为：增量解码保证跨 chunk 中文/emoji 正确，非法字节按替换字符处理且不阻断后续 `turn_end` 解析；`BffStreamTapTest` 已钉住 |
| CLD-9 | 部分动作回执保留业务 `error`/`reason` 字段 | 业务结果结构（队列恢复/审批拒绝/对话忙等），不是 HTTP 错误体；手写错误响应已统一 `code`，动作回执语义保持不变 |

## 等待 / 暂缓项

| 编号 | 事项 | 级别 | 当前状态 | 触发条件 / 下一步 |
|---|---|---|---|---|
| WAIT-1 | Cloud full 诊断性能 | P2 | 功能可用，历史 546–649s；见 [`cloud-diagnosis-performance-baseline-2026-12-11.md`](cloud-diagnosis-performance-baseline-2026-12-11.md) | 环境具备后复测 3 次 + 行为批准，再定轮次/模型/并行策略与发布门禁 |
| WAIT-2 | 真实长会话语料 / 上下文压缩评测 | P3 | 当前 3/12 条长会话；已跑 P0 18/18、P1 Qwen4 9/9 | 达到 12 条触发线后按 `scripts/check-real-corpus.sh` 统计复测 |
| WAIT-3 | 准确率基线 | P3 | 等待结果到期（约 2027-05-02） | 到期后用 `decision_ledger` 计算方向/超额/校准，不用 0/35 提前报基线 |
| WAIT-4 | q2 涨跌停建模 | P3 | 按此前决定不建模：前收盘缺失/≤0 时 `isLimitUp/isLimitDown` 返回 false，`hasVolume` 无数据也放行 | 停牌复牌等极端场景可能绕过涨跌停判断；仅在产品决定建模时补数据依赖与回测口径 |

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
- CLD-6 SSE tap 非法 UTF-8 回归：补非法字节后仍可解析后续 `turn_end` 的测试并确认“替换字符、不阻断流”为已接受行为；
- 支付回调 claim 所有权 token 与 `V10` 迁移；
- `watch:review` SSE 输出 `accountId` 泄漏；
- cloud 对象存储四参分页与 S3 服务端翻页；
- 手写错误响应 `code` 补齐与 local `ErrorText` 契约同步；
- local OpenAPI 生成脚本与 `skipFrontend` 文档修正；
- `PostgresJobStore` CAS 保存重试上限调整（消除并发测试偶发超限）。
