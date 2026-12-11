# PostgreSQL schema 审计与打磨

审计范围：`jujin-cloud` 的 `db/schema/cloud`（V1–V35）、`cloud-account`（V1–V9）
以及 `jujin-bff` 的资源迁移（V1–V7，`db/schema/bff`）。目标不是把所有类型重写一遍，而是先消除
会直接影响正确性、清理任务和常用查询的缺口。

## 本轮已处理

### 1. 对象表审计列

`cloud_object` 的 `updated_at` / `content_type` 原为 nullable：

- `updated_at` 为 NULL 时归档查询 `WHERE updated_at < ?` 会永久跳过；
- `content_type` 为 NULL 时接口返回类型不一致。

V34 先回填历史 NULL，再改为 `NOT NULL`；`cloud_object_archive.content_type`
同步收紧。新写入仍保留默认值。

### 2. 删除重复索引

- `cloud_object` 的 `(bucket, object_key)` 已有主键，额外 `idx_cloud_object_prefix`
  是纯重复索引，删除；
- `cloud_session_event` 的主键已覆盖 `(account_id, session_id, seq)`，删除重复的
  `idx_cloud_session_event_order`。

### 3. 补常用查询索引

| 表 | 索引 | 支撑查询 |
|---|---|---|
| `cloud_object` | `(updated_at)` | 归档/清理扫描 |
| `cloud_session` | `(account_id, updated_at DESC)` | 会话列表 |
| `cloud_schedule` | `(account_id, paused, next_fire_at)` | 到期任务扫描 |
| `cloud_schedule` | `(account_id, created_at DESC)` | 任务列表 |
| `cloud_schedule_run` | `(account_id, schedule_id, fired_at DESC)` | 运行历史 |
| `cloud_schedule_run` | `(account_id, status, heartbeat_at)` | 僵尸运行回收 |
| `cloud_scheduler_run` | `(job, started_at DESC)` | 最近一次基础设施调度 |
| `cloud_account` | `(user_id)` / `(updated_at DESC)` | 用户查找/账户目录 |
| `bff_wallet_tx` | `(account_id, created_at DESC)` | 钱包流水 |
| `bff_bill` | `(account_id, created_at DESC)` | 账单列表 |
| `bff_topup` | `(account_id, created_at DESC)` | 充值列表 |
| `bff_refresh_token` | `(expires_at)` | 过期 token 清理 |
| `bff_user` | `(account_id)` | 账户反查 |
| `bff_login_rate` | 主键 `bucket` + `(window_start)` | 多副本登录限流与清理 |

## 审计后仍保留的设计

这些不是遗漏，而是本轮不改：

1. **BIGINT epoch 与 TIMESTAMP 混用**
   Cloud 的会话/调度/run 使用 epoch 毫秒，BFF 和对象表使用 TIMESTAMP。
   统一类型会改端口契约和已有数据，收益不足以抵消迁移风险；新表沿用所在域
   的现有约定，跨域不强行统一。

2. **没有外键**
   多租户表按 `account_id` 逻辑隔离，清理和导入可能跨表批量执行；外键会增加
   批处理锁和删除顺序耦合。当前由端口实现和迁移测试保证一致性。

3. **`cloud_diagnosis_memory` 的数值/日期字段是 VARCHAR**
   这是历史端口契约（`raw_return`、`holding_days`、`as_of` 等），改成
   NUMERIC/INT/DATE 需要同时改本地实现与序列化；列为后续类型治理，不在本轮
   schema 迁移里做。

4. **`cloud_object` 是 BYTEA 单行存储**
   已有单对象大小上限和归档；没有做对象分块或分区。真到大对象阶段应接 S3/OSS，
   而不是继续把 PG 当大文件系统。

5. **索引迁移不是 CONCURRENTLY**
   Freeway 的迁移在一个事务里执行，V34 的 `CREATE INDEX` 会短暂阻塞写入。
   大数据量生产库应在维护窗口执行，并在上线后用 `pg_stat_user_indexes` 观察
   命中率；不要在没有备份的情况下直接跑。

## 对象压缩

V35 将 `cloud_object.content` 与 `cloud_object_archive.content` 的 TOAST 压缩设为
LZ4。只对超过 TOAST 阈值的对象有效；已有行需要表重写后才会重新压缩。

## 验收

- `CloudSchemaAuditTest`：校验对象列 NOT NULL、关键索引存在、重复索引已删除；
- `BffSchemaAuditTest`：校验 BFF 账户维度索引；
- PostgreSQL 实际库迁移到 cloud V34 / BFF V4；
- 全量 `mvn -Pcoverage -DskipFrontend=true verify`。
