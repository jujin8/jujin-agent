# 新 BFF V5 → V9 带数据迁移记录（2026-12-11）

## 结论

按要求直接迁移，**不做回滚演练**。使用现有新 BFF V5 schema
`bff_smoke_qwen4`（保留 1 个原有用户、5 条 PENDING 账单）启动真实 BFF，
由 `BffPostgres.migrate()` 顺序应用 V6–V9，schema 最终为 **9/9**，原有数据保留，
BFF 登录、钱包和充值回调均跑通。

> 注意：当前数据库里的 `bff` schema 是**旧独立 BFF** 的 `_migrations` 体系
> （V1–V7，表名如 `bff_bill_pending`/`bff_payment_order`），不是新 BFF 的
> V1–V9 schema；本文验证的是新 BFF 的 V5→V9 数据迁移，不包含旧 BFF 数据搬迁。

## 迁移前

```text
bff_schema_version: 1,2,3,4,5（均有 checksum）
bff_user:  1 行（qwen4smoke / local）
bff_bill:  5 行，全部 PENDING，金额 0
bff_topup: 0 行
bff_wallet: 0 行
```

## 执行

以 `currentSchema=bff_smoke_qwen4` 启动 BFF：

```bash
BFF_PORT=18180 \
BFF_AGENT_URL=http://127.0.0.1:1 \
BFF_USER_JWT_SECRET='<32+ chars>' \
BFF_AGENT_JWT_SECRET='<32+ chars>' \
BFF_DB_URL='jdbc:postgresql://127.0.0.1:5432/jujin8?currentSchema=bff_smoke_qwen4' \
BFF_DB_USERNAME=dzb BFF_DB_PASSWORD=root \
BFF_RECONCILE_INTERVAL_SECONDS=0 \
BFF_REFRESH_TOKEN_CLEANUP_INTERVAL_SECONDS=0 \
java -cp "jujin-bff/target/classes:$(cat /tmp/bff-migration-cp.txt)" \
  com.jujin.bff.http.BffApplication
```

BFF 启动后自动执行 V6–V9：

- V6 账单超时告警列 + `idx_bff_bill_alert_due`
- V7 充值渠道 `provider/channel/pay_url`
- V8 退款 `refund_ref/refunded_at/refund_attempts/refund_next_attempt_at` + 唯一索引
- V9 `bff_payment_event` 回调幂等账本 + 状态索引

## 迁移后

```text
bff_schema_version: 1..9，9 行，全部有 checksum
bff_user:  1 行（原有 qwen4smoke 保留）
bff_bill:  5 行，仍全部 PENDING，金额 0
bff_bill 新列: timed_out_at / alert_status / alert_attempts /
               alert_error / alert_next_attempt_at / alert_sent_at
bff_topup 新列: provider / channel / pay_url / refund_ref /
                refunded_at / refund_attempts / refund_next_attempt_at
bff_payment_event: 表存在
```

启动验证：

```text
GET  /healthz                 200 {"status":"ok"}
POST /bff/v1/auth/login       200，accessToken 正常签发
GET  /bff/v1/wallet           200，余额 0
POST /bff/v1/wallet/topups    201，创建 5.00 CNY 充值单
POST /bff/v1/payments/callback 200，订单 PENDING → PAID，钱包 5.00
```

为验证登录，迁移前额外插入临时用户 `migrate-smoke`；验证完成后已删除该用户、
充值单和钱包记录，原 schema 数据恢复到 1 用户 / 5 账单 / 0 充值 / 0 钱包，
schema 保持 V9。

## 后续：V9 成为唯一基线

2026-12-11 后续已删除 V1–V8 迁移文件，把完整 schema 合并为
`V9__baseline.sql`；已有 V5、旧 V9 和空 schema 均实跑通过，账本只保留 V9。
详见 [`bff-v9-baseline-2026-12-11.md`](bff-v9-baseline-2026-12-11.md)。

## 未覆盖

- 不回滚，不回退到 V5；
- 不搬迁旧独立 BFF（`bff` schema）的历史计费/支付数据；
- 不验证真实支付渠道；真实账号联调见
  [`payment-real-account-integration.md`](payment-real-account-integration.md)。
