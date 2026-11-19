# 多副本状态归属矩阵（2026-11-18）

> 审计 `docs/audit-2026-11-18.md` P0-3/P0-4 的收敛记录。原则：
> **Nginx 静态 upstream 不是状态共享机制**；同一个 job/run 的后续请求必须能落到任意副本。

| 状态 | local | cloud 当前实现 | 跨副本语义 | 下一步 |
|---|---|---|---|---|
| deep_diagnosis run | `FileRunStore`（文件） | **`PostgresRunStore`（V20）** | 查询/取消跨副本可见；执行仍在本副本 | 取消信号改为 DB 轮询/lease，彻底停手 |
| LLM 历史重放 | `FileRunStore` | **`PostgresRunStore`（V20）** | 查询/取消跨副本可见；执行仍在本副本 | 同上；结果 JSON 已在对象存储共享 |
| 用户定时任务 | `ScheduleStore` + lease | `PostgresScheduleStore` | 共享，CAS 认领 | — |
| 基础设施调度 | 内存租约 | `cloud_scheduler_lease` + job lock | 共享，自动选主 | — |
| 会话审批授权 | 内存 + TTL | `cloud_approval_grant` + `expires_at`（V19） | 共享，24h TTL；归档/永久删除清理 | — |
| 量化回测 | `FileJobStore`（`runtime/jobs`） | **`PostgresJobStore`（V25 `cloud_job`）** | 状态/进度/取消跨副本可见；执行仍在本副本 | execution lease（同名任务只允许一个副本执行） |
| 批量评分 | `FileJobStore` | 同上 | 状态/取消跨副本可见；结果文件仍在本副本 | 结果正文共享 |
| 因子预计算 | `FileJobStore` | 同上 | 状态跨副本可见（无取消端点） | execution lease |
| 数据回填 | `FileJobStore` | 同上 | 状态/进度/取消跨副本可见；paused 写 `INTERRUPTED` 可续跑 | execution lease；quote 本地存储边界 |
| 自选 | 文件 | `cloud_watchlist` + `version`（V21） | CAS 重试，并发添加/删除不互相覆盖 | — |
| 组合 | 文件 | `cloud_portfolio` + `version`（V22） | 服务层 CAS 冲突重载重试 | — |
| 长期记忆 | 文件 | `cloud_memory` + `version`（V23） | 写入 CAS 重试；读缓存 5s TTL | — |
| 画像 | 文件 | `cloud_user_profile` + `version`（V24） | PUT 冲突回 409，不静默覆盖 | — |

## 长任务共享状态的语义

- **提交在 A、查询在 B**：`/api/backtest/progress`、`/api/batch/status`、`/api/precompute/status`、
  `/api/data/backfill/progress` 都读 `JobStore`，B 能看到 A 的任务与进度；
- **取消在 B**：写共享 `CANCELLED`；A 在执行边界（回测按交易日、回填按股票、批量评分在评分结束后）
  查询 `isCancelled` 并停手，随后把终态写回共享状态；
- **重启不撒谎**：启动钩子 `agent.jobs.sweep` 把残留 `RUNNING` 改成 `INTERRUPTED`（原 RUNNING 不会永远挂着）；
- **滚动重启的边界**：cloud 多副本滚动重启时，启动清理会把其他副本正在跑的任务短暂标成 `INTERRUPTED`；
  执行方下一次进度写入会刷回 `RUNNING`；取消仍可生效（`cancel` 接受 `RUNNING`/`INTERRUPTED`）；
- **保留期**：local 的 `runtime/jobs` 进 14 天 TTL 清理；cloud `cloud_job` 行很小，暂不清理。

## 当前边界（不在本次范围）

1. **执行仍在本副本**：提交副本进程退出后任务不会自动续跑（状态会被启动清理标成中断）；
2. **没有分布式互斥**：两个副本同时触发同类长任务仍可能同时执行（调度器有 leader lease，正常路径不会）；
3. **结果正文仍在副本本地磁盘**（`outputs/batch`、回测快照）：跨副本查询能拿到状态与汇总，
   不保证拿到 `topScores` 明细；
4. 自选/组合/记忆/画像已加版本 CAS；并发写冲突会重试或明确 409。
