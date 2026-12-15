# 多副本状态归属矩阵（2026-11-18，2026-12-11 校正）

> 审计 `docs/archive/audit-2026-11-18.md` P0-3/P0-4 的收敛记录。原则：
> **Nginx 静态 upstream 不是状态共享机制**；同一个 job/run 的后续请求必须能落到任意副本。
>
> **2026-12-11 校正**：CloudRunner 实际只注册了 `DiagnosisCloudJobHandler`。回测、批量评分、
> 因子预计算、数据回填虽有 `PostgresJobStore`/`cloud_run_job` 持久化与队列 schema，
> 但**没有对应的 CloudJobHandler，也没有 cloud 执行路由**；不要把这些行理解为“已由 cloud
> Worker 执行”。之前矩阵中的“已接 durable Worker”是错误描述。

| 状态 | local | cloud 当前实现 | 跨副本语义 | 下一步 |
|---|---|---|---|---|
| deep_diagnosis run | `FileRunStore`（文件） | **`PostgresRunStore`（V20）+ `cloud_run_job`（V26）** | 查询/取消跨副本可见；API 原子创建 run+`cloud_run_job`，Cloud Runner 领取执行；领域终态写与队列 heartbeat/complete/fail/retry 均用 `RunLease(ownerId, attempt)` 做 fencing | 已完成 durable dispatch/lease；跨进程取消由 Worker 轮询共享状态 |
| LLM 历史重放 | `FileRunStore` | **`PostgresRunStore`（V20）** | 查询/取消跨副本可见；执行仍在本副本 | 同上；结果 JSON 已在对象存储共享 |
| 用户定时任务 | `ScheduleStore` + lease | `PostgresScheduleStore` | 共享，CAS 认领 | — |
| 基础设施调度 | 内存租约 | `cloud_scheduler_lease` + job lock | 共享，自动选主 | — |
| 会话审批授权 | 内存 + TTL | `cloud_approval_grant` + `expires_at`（V19） | 共享，24h TTL；归档/永久删除清理 | — |
| 量化回测 | `FileJobStore`（`runtime/jobs`） | `PostgresJobStore`（V25）+ `cloud_run_job`（V26）+ 对象结果适配器**存在**，但 **CloudRunner 未注册 BacktestCloudJobHandler**；Cloud HTTP 无回测路由 | **cloud 回测未启用**：没有消费者，跨副本执行/checkpoint 不适用 | 若产品决定启用 cloud 回测，先加 handler/注册/API/tool，再做幂等 checkpoint；当前只保留 local 回测 |
| 批量评分 | `FileJobStore` | `PostgresJobStore` + `cloud_run_job` + 对象存储适配器**存在**，但 **CloudRunner 未注册批量评分 handler** | 状态持久化 schema 存在，**cloud 执行未启用** | 启用前不加 execution lease 语义；当前只按 local 路径验证 |
| reference | `FinDataStore` + caches（SQLite） | **V28/V29 active ingest + `Postgres*Store` 读写适配器** | 财报/新闻/公告/估值/两融/资金流/一致预期/板块跨副本可读；在线写均已端口化 | 旧 ingest 由 `CloudDataRetention` 保留 active + 最近 N 版 |
| quote.bars / adj_factor / daily_universe | `KlineStore`（SQLite） | **V30 active ingest + `PostgresKlineStore` / `PostgresKlineWriter` / `PostgresAdjFactorWriter` + `CloudDerivedDataRefresher`** | K 线/复权因子跨副本可读；在线写入走 writer 端口，`CloudDataRefresh` 刷新 bars 后由派生刷新补 `cloud_daily_universe`；`PostgresKlineWriter` 写入前按年 `ensureYear`，`CloudBarPartitionManager` 幂等建 `cloud_bars_yYYYY`；default 仅兜底 | 2026-12-11 核对：在线写与分区滚动已具备；`CloudBarPartitionMigrator` 支持 default 数据迁移 |
| 公共数据旧 ingest | — | `CloudDataRetention` | 保留 active + 最近 N 版；支持 archive 动态年份与 dry-run | 已接入每日 cleanup（`agent.cloud.ingest.keep-versions`） |
| bars 分区滚动 | — | `CloudBarPartitionManager` | 在线写入前按年幂等创建 `cloud_bars_yYYYY`；default 有数据时告警兜底 | `CloudBarPartitionMigrator` 支持 dry-run/事务迁移 |
| 存储统计 | — | `CloudStorageStats` + `GET /internal/v1/metrics/storage` | dataset/ingest/行数、bars 分区、default 行数、对象字节数 | 已提供只读 JSON 面板数据端点；Cloud 不托管 UI，可视化由外部运维客户端接入 |
| factor / tech v2 | `PrecomputedFactorStore`（SQLite） | **V31 active ingest + `PostgresFactorStore` + `FactorWriteSessionPort` + `FactorArchiveImporter`** | v2 compact payload、catalog、caliber guard；预计算原子 promote；archive 按年份路由 | 2026-12-11 核对：archive 旧版本由 `CloudDataRetention` 动态年份清理；本地 `FactorArchiver` 负责按年分区，已具备 |
| 因子预计算 | `FileJobStore` | `PostgresJobStore` + `cloud_run_job` + `PostgresFactorStore` / `PostgresMarketSnapshotStore`（V27）**共享数据面存在**，但 **CloudRunner 未注册预计算 handler** | 因子/快照数据可跨副本读，**预计算 cloud 执行未启用** | `sync()` 缺口检测仍同步；启用前不宣称 durable worker |
| 数据回填 | `FileJobStore` | `PostgresJobStore` + `cloud_run_job` schema**存在**，但 **CloudRunner 未注册回填 handler** | 状态 schema 存在，**cloud 执行未启用** | 当前不执行 cloud 回填；若启用，需先补 handler 和公共数据版本化写入 |
| 自选 | 文件 | `cloud_watchlist` + `version`（V21） | CAS 重试，并发添加/删除不互相覆盖 | — |
| 组合 | 文件 | `cloud_portfolio` + `version`（V22） | 服务层 CAS 冲突重载重试 | — |
| 长期记忆 | 文件 | `cloud_memory` + `version`（V23） | 写入 CAS 重试；读缓存 5s TTL | — |
| 画像 | 文件 | `cloud_user_profile` + `version`（V24） | PUT 冲突回 409，不静默覆盖 | — |

## 长任务共享状态的语义

> 以下语义目前只对 **local 执行**和 **cloud diagnosis** 成立；回测/批量评分/预计算/回填
> 没有 cloud handler，不能按四类任务跨副本执行来理解。

- **提交在 A、查询在 B**：local 的 `/api/backtest/progress`、`/api/batch/status`、
  `/api/precompute/status`、`/api/data/backfill/progress` 都读 `JobStore`；cloud 目前只对
  diagnosis 有执行/查询语义；
- **取消在 B**：写共享 `CANCELLED`；A 在执行边界（回测按交易日、回填按股票、批量评分在评分结束后）
  查询 `isCancelled` 并停手，随后把终态写回共享状态；
- **重启不撒谎**：local 启动钩子 `agent.jobs.sweep` 把残留 `RUNNING` 改成 `INTERRUPTED`；
  cloud 共享存储跳过盲目启动清理，交由 durable queue lease/Worker 恢复，避免 API 重启误伤其它副本；
- **滚动重启的边界**：cloud 诊断 job 使用 `cloud_run_job` 的 `SKIP LOCKED` 领取与租约；
  Worker 崩溃后租约过期可由另一副本重领；
- **保留期**：local 的 `runtime/jobs` 进 14 天 TTL 清理；cloud `cloud_job` 行很小，暂不清理。

## 当前边界（不在本次范围）

1. **只有 `diagnosis.full` 在 cloud 有 durable Worker**。`backtest` / `batch-score` /
   `precompute` / `data-backfill` 只有持久化/队列 schema 和部分数据面，**没有 CloudJobHandler**；
   这些能力当前只在 local 执行，cloud 回测 checkpoint 不适用；
2. **诊断跨进程取消是轮询式**：Worker 在每个心跳窗口观察共享 `CANCELLED`，再在 DAG
   节点边界协作停止；已经发出的 LLM 调用会自然返回；
3. **预计算的因子/快照数据面已共享**：`PostgresFactorStore` /
   `PostgresMarketSnapshotStore`（V27）已接 cloud primary；但预计算 cloud handler
   未注册，不能宣称 durable 执行；data-backfill 仍缺版本化公共数据写入；
4. 自选/组合/记忆/画像已加版本 CAS；并发写冲突会重试或明确 409。
