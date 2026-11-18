# 多副本状态归属矩阵（2026-11-18）

> 审计 `docs/audit-2026-11-18.md` P0-3/P0-4 的收敛记录。原则：
> **Nginx 静态 upstream 不是状态共享机制**；同一个 job/run 的后续请求必须能落到任意副本。

| 状态 | local | cloud 当前实现 | 跨副本语义 | 下一步 |
|---|---|---|---|---|
| deep_diagnosis run | `FileRunStore`（文件） | **`PostgresRunStore`（V20）** | 查询/取消跨副本可见；执行仍在本副本 | 取消信号改为 DB 轮询/lease，彻底停手 |
| 用户定时任务 | `ScheduleStore` + lease | `PostgresScheduleStore` | 共享，CAS 认领 | — |
| 基础设施调度 | 内存租约 | `cloud_scheduler_lease` + job lock | 共享，自动选主 | — |
| 会话审批授权 | 内存 + TTL | `cloud_approval_grant` + `expires_at`（V19） | 共享，24h TTL；归档/永久删除清理 | — |
| 量化回测 | `BacktestJobService` 内存 | 同左（进程内） | **不共享**：提交在 A、查询在 B 会看不到 | 共享 job store 或粘性路由 |
| 批量评分 | `BatchScoringService` 内存标志 | 同左 | **不共享** | 同上 |
| 因子预计算 | static/volatile 进度 | 同左 | **不共享** | 同上 |
| 数据回填 | 实例 running/cancelled | 同左 | **不共享** | 同上 |
| 自选 | 文件 | `cloud_watchlist` + `version`（V21） | CAS 重试，并发添加/删除不互相覆盖 | — |
| 组合 | 文件 | `cloud_portfolio` + `version`（V22） | 服务层 CAS 冲突重载重试 | — |
| 长期记忆 | 文件 | `cloud_memory` + `version`（V23） | 写入 CAS 重试；读缓存 5s TTL | — |
| 画像 | 文件 | `cloud_user_profile` + `version`（V24） | PUT 冲突回 409，不静默覆盖 | — |

## 当前部署建议

1. 多副本只用于**无长任务**的流量分担，或给 BFF/Nginx 配置按 jobId 的粘性路由；
2. 不要在没有共享 job store 时把 `/api/backtest/*`、`/api/batch/*`、`/api/precompute/*`、
   `/api/data/backfill` 的提交与查询拆到不同副本；
3. 自选/组合/记忆/画像已加版本 CAS；并发写冲突会重试或明确 409；
4. 下一步统一 long-job store（回测/批量/预计算/回填）。
