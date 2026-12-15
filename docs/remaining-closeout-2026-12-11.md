# 剩余收口项清单（2026-12-11）

> 状态：**当前没有必须立即执行、且不依赖外部条件或行为批准的 P0/P1 代码项**。
> 本文按优先级记录仍未完成的收口；已完成项只在需要说明边界时出现。
> 逐项剩余风险、已有防护与触发条件见 [`risk-register.md`](risk-register.md)；
> 相关历史基线见 [`refactor-state.md`](refactor-state.md)。

## 优先级说明

- **P0**：支付、生产可用性或数据安全的前置条件；
- **P1**：生产验收、多副本正确性或重要运维能力；
- **P2**：工程优化、契约/测试收口；
- **P3**：需要更多真实数据或等待结果到期；
- **暂不适用 / 已收尾**：当前能力边界或已明确不做的方向。

## P0：外部条件阻塞

| 事项 | 状态 | 需要的前置条件 | 完成标准 |
|---|---|---|---|
| 真实支付宝/微信账号联调 | 阻塞 | 沙箱/商户凭据、公网 HTTPS 回调、测试付款人 | 按 [`payment-real-account-integration.md`](payment-real-account-integration.md#0-待办清单执行顺序) 完成支付、退款、重复通知和失败路径 |
| 迁移旧 0.1.x 数据 | 代码已关闭，运维前置未执行 | 生产备份 + 离线迁移演练 | 旧数据先离线迁移，再启动当前版本；不得依赖已删除的运行时自动迁移 |

> 真实支付联调所需的代码校验（金额、`app_id`、`mchid`/`appid`）已完成；剩余是外部账号和回调条件。

## P1：生产验收与正确性

| 事项 | 状态 | 说明 / 下一步 |
|---|---|---|
| 真实公网 Nginx/TLS/SSE | 待外部条件 | 本机生产配置、HTTP/2、TLS1.2/1.3、聊天/events SSE 已通过；仍需真实域名/证书链、CDN/WAF、真实 Cloud/Agent 和生产 PG |
| 有效企业 Webhook 成功投递 | 待外部条件 | 通用 HTTPS/HMAC、三家无效 token 的真实 200+errcode FAILED 已验证；仍需企业微信/钉钉/飞书有效 token 的成功投递、限流和签名接受 |
| quote universe 在线写/分区滚动 | 已完成核对（2026-12-11） | `CloudDataRefresh` 写 bars 后派生刷新补 `cloud_daily_universe`；`PostgresKlineWriter` 写前 `ensureYear`，`CloudBarPartitionManager` 幂等建年分区；`CloudBarPartitionMigrator` 支持 default 数据迁移 |
| factor archive 旧版本清理/分区滚动 | 已完成核对（2026-12-11） | 本地 `FactorArchiver` 按年分区；cloud `CloudDataRetention` 动态清理 `factor.archive.*` 旧 ingest；`CloudDataRetentionTest#cleansDynamicFactorArchiveDatasetWithTwoTables` 覆盖 |

## P2：内部工程收口

| 事项 | 状态 | 说明 / 下一步 |
|---|---|---|
| data-backfill 版本化公共数据面 | 暂不适用 | CloudRunner 当前未注册回填 handler，cloud 回填未启用；本地回填继续用本地数据面。若启用 cloud 回填，才需要补版本化公共数据写入 |
| 事件盯盘 pending 队列持久化 | 已完成（2026-12-11） | 启动时从 `watch_event` + `watch_review.eventIds` 重建未复核 pending，`WatchScanner.scan()` 恢复并安排 flush；失败复核/上限跳过不重排，崩溃中未写 review 的事件 at-least-once 恢复 |
| 存储统计面板 | 端点已完成（2026-12-11） | `GET /internal/v1/metrics/storage` 返回完整只读 JSON（dataset/分区/对象存储，含 archive/corrupt/oversized）；Cloud 不托管 UI，面板由外部运维客户端接入 |
| API 契约收紧 | metrics 域已完成（2026-12-15） | cloud 契约 104 ops；metrics 域 6 条路由已绑定命名 schema（`SystemReport`/`LlmReport`/`DebateReport`/`InvalidationReport`/`ToolFreshnessReport`/`StorageStatsView`，前五个与 local 快照共用组件定义）；`check-contracts.py` 增加三份契约 `$ref` 完整性校验；其余 cloud 端点仍为通用 `object`，按域渐进补；local 9 条非 JSON 路由不套 JSON schema |
| 信息获取 P1/P2/P3 | 已完成（2026-12-11） | `web_search`/`web_fetch`/`doc_search` 经 EvidenceGateway 并分配 `[E#]`；P2 工具摘要 + 跨轮证据卡片进动态 prompt（静态 CORE 不变）；P3 报告/记忆语料与 `doc_search` 已具备；向量检索按触发条件（>2000 篇或召回失败率 >20%）暂不引入 |
| CI 提速与 37 reactor 合并评估 | 已完成（2026-12-11） | 不合并 37 reactor；修复 Cloud smoke 依赖/路由；`KlineWindowBackfillTest` 退避注入后全量测试约 320s → 161s；纯文档变更跳过 smoke |
| 额外压测 | 可选 | Quote 1M、Factor 5M、多进程 SIGKILL 接管、目标部署盘对象存储复测；已有跨 JVM `halt(0)` 接管 |

## P2/P3：暂不适用或等待

| 事项 | 状态 | 说明 |
|---|---|---|
| Cloud 回测/批量评分/预计算/回填 handler | 暂不适用 | CloudRunner 当前只注册 `DiagnosisCloudJobHandler`；这些任务没有 cloud 执行路由，checkpoint/lease 不适用。若产品要启用，先加 handler/注册/API/tool，再做幂等 |
| Cloud full 诊断性能 | 已收尾记录 | 功能可用，历史 546–649s；优化待环境复测 + 行为批准，见 [`cloud-diagnosis-performance-baseline-2026-12-11.md`](cloud-diagnosis-performance-baseline-2026-12-11.md) |
| 真实长会话语料 | 等待积累 | 当前 3/12 条；未到统计触发线，已跑 P0 18/18、P1 Qwen4 9/9 |
| 准确率基线 | 等待到期 | 预计约 2027-05-02；到期后用 `decision_ledger` 计算方向/超额/校准 |

## 建议推进顺序

当前外部条件不可用时，优先做不依赖新账号的内部项：

1. **其余 cloud API 契约按域收紧**：storage stats 与 metrics 域已建模，其余端点按优先级补 DTO。
2. **外部条件项**：真实支付、公网入口、有效 Webhook、旧数据迁移演练仍等资源到位。

真实支付、公网入口、有效企业 Webhook 和旧数据迁移演练仍需外部/运维条件，不能靠本地桩替代。
