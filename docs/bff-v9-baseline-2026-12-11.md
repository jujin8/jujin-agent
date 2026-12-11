# 新 BFF V9 基线收口（2026-12-11）

## 结论

V1–V8 迁移文件已删除，`V9__baseline.sql` 成为唯一基线；`migrations.txt` 只列
V9。新库、已有 V5 数据 schema、已有旧 V9 数据 schema 三种情况都实跑通过。

> 这是新 BFF 的 `bff_schema_version` 体系。数据库里的旧独立 BFF `bff` schema
> 使用 `_migrations`，不会被新 BFF 静默迁移；启动时会明确拒绝。

## 做了什么

- 新增完整基线 `V9__baseline.sql`：钱包、钱包流水、账单（含告警列）、充值
  （含渠道/退款列）、refresh token、用户、登录限流、支付回调事件账本及索引。
- 删除 `V1__init.sql` 到 `V8__topup_refund.sql` 的历史文件。
- `BffPostgres.migrate()`：
  - 空 schema 应用 V9；
  - V5 schema 应用 V9 基线补表/补列，再删除 V1–V8 的历史账本行；
  - 已有 V9 schema 认领新 baseline checksum，不重放 SQL；
  - 检测到只有 `_migrations` 的旧 BFF schema 时拒绝迁移。
- `bff_schema_version` 最终只保留 V9 一行。

## 实跑验证

### 1. 已有 V5 数据 → V9

构造 `bff_v5_baseline_test`：V1–V5 表 + 1 用户 / 1 账单 / 1 充值单。
启动真实 BFF 后：

```text
bff_schema_version        仅 V9
bff_bill 告警列           3 个关键列存在
bff_topup 支付/退款列     4 个关键列存在
bff_user / bff_bill / bff_topup  数据保留（各 1 行）
GET  /healthz             200
POST /auth/login          200
POST /payments/callback   200，充值 PAID，钱包 5.00
```

测试 schema 验证后已删除。

### 2. 已有旧 V9 → 新 baseline

`bff_smoke_qwen4` 原账本为 V1–V9（旧 V9 checksum）。启动新 BFF 后：

```text
bff_schema_version        仅 V9
bff_user                  1 行（原用户保留）
bff_bill                  5 行（原 PENDING 账单保留）
bff_payment_event         表存在
GET /healthz              200
```

### 3. 空 schema → V9

新建空 schema 启动 BFF：

```text
bff_schema_version        仅 V9
表数量                    9（含版本表）
GET /healthz              200
```

## 后续

- 后续 schema 变更必须新增 `V10+`，不得修改 `V9__baseline.sql`；
- 旧独立 BFF（`bff` schema，`_migrations`）如需保留历史数据，必须单独做数据搬迁，
  不是本次 V5→V9 迁移的一部分；
- 真实支付账号联调仍见 [`payment-real-account-integration.md`](payment-real-account-integration.md)。
