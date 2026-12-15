# 剩余风险清单

> 最后更新：2026-12-15。记录当前仍未收口的已知风险、已有防护和下一步触发条件。
> 收口后从本表移除并记入 [`CHANGELOG.md`](../CHANGELOG.md)；外部条件满足或产品决定变化时
> 同步更新 [`remaining-closeout-2026-12-11.md`](remaining-closeout-2026-12-11.md)。

## 优先级说明

- **P1**：资金/生产正确性残留，当前有防护但未彻底消除；
- **P2**：工程一致性、安全边界或契约收口；
- **P3**：等待数据/环境/行为批准，或已明确暂不做的方向。

## 支付 / 退款

| 编号 | 风险项 | 级别 | 当前状态 / 防护 | 下一步 / 触发条件 |
|---|---|---|---|---|
| PAY-1 | 支付宝回调缺少 `timestamp`/`notify_time` 直接 401 | P2 | 既定防重放策略；缺失/非法/超容差统一 401 `REPLAY_REJECTED` | 旧格式或无时间通知需人工核对渠道记录后处理；不自动放宽验签窗口 |
| PAY-2 | 退款查无单只做宽限回退，不自动重新发起退款 | P1 | 扣款提交后、渠道请求前崩溃：支付宝/微信查询映射 `NOT_FOUND`，后台对账宽限两次后按 `FAILED` 回退 `PAID` 并退回钱包；渠道已受理时后续查询/回调按 `refundRef` 幂等收敛 | 极窄窗口内若渠道延迟导致先回退，仍依赖后续回调/查询收敛；如需彻底消除，补“按原 refundRef 重新查询/重发”策略并做真实商户联调 |
| PAY-3 | 回调事件 90 天清理后的极晚重试 | P2 | `bff_payment_event` 的 `PROCESSED` 默认保留 90 天（`BFF_PAYMENT_EVENT_RETENTION_DAYS` 可配）；业务处理幂等 | 极端晚到重试会按新事件处理；若需永久防重放，需扩展事件账本保留策略/归档 |
| PAY-4 | 真实支付宝/微信账号联调未完成 | P0（外部） | 本地签名桩与金额/渠道身份校验已覆盖；缺少真实商户与公网回调条件 | 沙箱/商户凭据、公网 HTTPS 回调、测试付款人到位后按 [`payment-real-account-integration.md`](payment-real-account-integration.md) 执行 |

## Runner / 租约

| 编号 | 风险项 | 级别 | 当前状态 / 防护 | 下一步 / 触发条件 |
|---|---|---|---|---|
| RUN-1 | 失租后的取消是协作式的；`abandoned` 检查到 DB 写入间有极窄翻转窗口 | P1 | 已发出的 LLM 调用/当前 DAG 节点会跑完；失租时停止写共享终态并清理结果对象；终态写入依赖队列 `lease_owner` CAS | 保留为最终一致窗口；若出现重复终态告警，再评估把租约持有凭据下沉到 run 终态条件更新 |
| RUN-2 | 刚完成、心跳尚未观测到失租时仍可能写一次队列终态 | P2 | `lease_until` 保护 + `lease_owner` CAS 兜底；失租后不 complete/retry/fail | 观察多副本极端网络分区场景；必要时让 run 终态写与队列完成共享同一租约条件 |

## Cloud / 运维 / 安全边界

| 编号 | 风险项 | 级别 | 当前状态 / 防护 | 下一步 / 触发条件 |
|---|---|---|---|---|
| CLD-1 | CloudRunner 只注册 diagnosis handler | P2 | precompute / 回测 / 批量评分 / data-backfill 无 cloud 执行路由，cloud 回填未启用；本地仍走本地数据面 | 需要 cloud 执行这些任务时先补 handler/注册/API/tool、版本化公共数据面与端到端验证 |
| CLD-2 | 无 RBAC | P2 | 运维端点靠 BFF 白名单拒绝（deny-by-default）+ 私网直连 Agent + 内部 JWT；云上安全加固由部署运维负责 | 需要多角色运维权限时补角色权限模型；当前不把开发阶段安全项当阻塞 |
| CLD-3 | 云端 notification SSE 未启用 | P2 | 云端诊断流已使用 fetch + ReadableStream 携带 Bearer 并支持 401 刷新；通知流目前只在本地启用 | 云端需要实时通知时用同样的 fetch-SSE 方案接入 BFF，并验证断线重连/事件语义 |
| CLD-4 | SSE 全局事件仍投给所有登录用户 | P3 | 采集进度、回测/预计算进度事件不含账户数据，属现有产品语义；账户内事件按账户投递且不再输出 `accountId` | 若未来事件携带账户敏感信息，需改为按账户过滤后再投递 |
| CLD-5 | BFF 请求体上限为进程级配置 | P2 | `BFF_MAX_REQUEST_BYTES`（默认 1 MiB，非法 `Content-Length` 按实际读取 `limit+1` 判定，超限 413）来自系统属性/环境变量 | 修改上限需重启；若需按路由/账户动态调整，再迁移到运行期配置 |
| CLD-6 | BFF SSE tap 对非法 UTF-8 做替换字符、不阻断流 | P3 | 增量解码保证跨 chunk 中文/emoji 不被切断；非法字节以替换字符处理，turn_end 解析仍继续 | 保持“不因非法字节阻断转发”；若需要审计非法帧,另加计数/日志而非中断流 |
| CLD-7 | 对象存储二参 `list(bucket, prefix)` 仍返回全部 | P2 | cloud S3/Postgres 四参分页已走服务端（S3 continuation-token、Postgres LIMIT/OFFSET）；旧二参保持兼容语义，local 文件/内存四参仍为内存切片 | 大 bucket 调用方显式使用四参分页；如 local 大目录成为瓶颈再补文件级分页 |
| CLD-8 | 其余 cloud API 契约仍为通用 `object` | P2 | metrics 域（6 条路由）与 storage stats 已绑定命名 schema；`check-contracts.py` 校验 `$ref` 完整性 | 按域逐步补 DTO（wallet/billing/session/chat 等），每次更新后跑 `python3 scripts/gen-cloud-contract.py` 并 review diff |
| CLD-9 | 部分动作回执保留业务 `error`/`reason` 字段，非统一错误 envelope | P3 | 队列恢复/审批拒绝/对话忙等动作回执是业务结果结构，不是 HTTP 错误体；手写错误响应已统一补 `code` | 若前端需统一消费，再在客户端按动作类型解析，不改变后端动作回执语义 |
| OPS-1 | 真实公网 Nginx/TLS/SSE 未验收 | P1（外部） | 本机生产配置、HTTP/2、TLS1.2/1.3、聊天/events SSE 已通过 | 真实域名/证书链、CDN/WAF、真实 Cloud/Agent 与生产 PG 到位后验收 |
| OPS-2 | 有效企业 Webhook 成功投递未验收 | P1（外部） | 通用 HTTPS/HMAC 与三家无效 token 真实错误判定已验证 | 企业微信/钉钉/飞书有效 token 逐家验证成功投递、限流与签名 |
| OPS-3 | 旧 0.1.x 数据尚未离线迁移演练 | P0（外部） | 运行时自动迁移已删除，代码侧已关闭；旧数据需离线迁移后再启动当前版本 | 生产备份 + 离线迁移演练完成后回填证据 |

## 等待 / 暂缓项

| 编号 | 事项 | 级别 | 当前状态 | 触发条件 / 下一步 |
|---|---|---|---|---|
| WAIT-1 | Cloud full 诊断性能 | P2 | 功能可用，历史 546–649s；见 [`cloud-diagnosis-performance-baseline-2026-12-11.md`](cloud-diagnosis-performance-baseline-2026-12-11.md) | 环境具备后复测 3 次 + 行为批准，再定轮次/模型/并行策略与发布门禁 |
| WAIT-2 | 真实长会话语料 / 上下文压缩评测 | P3 | 当前 3/12 条长会话；已跑 P0 18/18、P1 Qwen4 9/9 | 达到 12 条触发线后按 `scripts/check-real-corpus.sh` 统计复测 |
| WAIT-3 | 准确率基线 | P3 | 等待结果到期（约 2027-05-02） | 到期后用 `decision_ledger` 计算方向/超额/校准，不用 0/35 提前报基线 |
| WAIT-4 | q2 涨跌停建模 | P3 | 按此前决定不建模：前收盘缺失/≤0 时 `isLimitUp/isLimitDown` 返回 false，`hasVolume` 无数据也放行 | 停牌复牌等极端场景可能绕过涨跌停判断；仅在产品决定建模时补数据依赖与回测口径 |

## 本轮已收口（2026-12-15）

以下风险已修复并记录于 [`CHANGELOG.md`](../CHANGELOG.md)，不再作为现存条目追踪：

- 退款崩溃窗口：支付宝退款回查、微信查无单/状态归一、宽限后自动回退；
- 支付回调 claim 所有权 token 与 `V10` 迁移；
- `watch:review` SSE 输出 `accountId` 泄漏；
- cloud 对象存储四参分页与 S3 服务端翻页；
- 手写错误响应 `code` 补齐与 local `ErrorText` 契约同步；
- local OpenAPI 生成脚本与 `skipFrontend` 文档修正；
- `PostgresJobStore` CAS 保存重试上限调整（消除并发测试偶发超限）。
