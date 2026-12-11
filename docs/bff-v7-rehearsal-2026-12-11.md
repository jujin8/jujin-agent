# BFF V7 迁移演练（2026-12-11）

> 结论：V7 的 `DROP` + 告警字段迁移已在隔离的 PostgreSQL schema 上完成
> 备份、前向迁移、重复执行和备份恢复；没有触碰真实 `bff` schema。

## 1. 范围与归属

本次使用的 V7 文件在**已归档的独立 BFF 仓库**：

```text
/Users/dzb/Projects/_archive/jujin-bff-2026-12-11/src/main/resources/db/migration/V7__retire_legacy_billing_and_alert.sql
```

注意：合入 `jujin-agent` 的 `jujin-bff` 是新的 BFF schema（`bff_bill` /
`bff_wallet_tx` 等），**没有** `bff_billing_reservation` / `bff_model_price`，
因此 V7 不能直接套到新 BFF；它属于仍在独立仓库维护的历史 BFF 部署。

## 2. 演练环境

- PostgreSQL 18，本机 `jujin8`。
- 新建隔离 schema：`bff_v7_rehearsal_20261211_113649`（演练后已 DROP）。
- 先按顺序执行 V1–V6，构造“V7 前”schema；未触碰 `bff` / `bff_it`。
- 写入样例：用户、钱包、usage、旧 `bff_model_price`、
  旧 `bff_billing_reservation`、两条 `bff_bill_pending`
  （一条 `TIMEOUT`，一条 `DONE`）。

## 3. 结果

| 检查 | 结果 |
|---|---|
| 迁移前 `pg_dump -n <schema>` 备份 | 23,236 bytes，可恢复 |
| V7 执行两次 | 两次成功；`DROP/ADD IF NOT EXISTS` 可重跑 |
| 旧表 `bff_billing_reservation` / `bff_model_price` | 0 张 |
| `bff_bill_pending` 告警列 | 5/5 存在 |
| `idx_bill_pending_alert_due` | 存在 |
| `bff_billing_usage` 行数 | 1（保留） |
| 旧 `TIMEOUT` 行 | `alert_status=PENDING`，`alert_next_attempt_at` 非空 |
| `DONE` 行 | `alert_status=NONE` |
| 备份恢复 | 旧 2 张表、2 条 pending 行恢复，告警列不存在 |

应用层验证（归档 BFF 仓库）：

```text
BffChatProxyTest: 7 passed（含 legacyBillingTablesAreDropped、告警发送/重试）
LegacyBillingRetiredTest: 1 passed
```

## 4. 生产前注意

1. 若生产仍运行独立 BFF，V7 属于不可逆 DROP：执行前必须保存
   `pg_dump -n bff`，并确认所有应用实例已停止写入旧表。
2. 合入 `jujin-agent` 的新 BFF schema 不含旧表；不要在生产上把 V7
   误指向新 BFF schema。
3. V7 的迁移版本账本/checksum 由各自 BFF 的迁移器管理；本演练验证了 SQL
   与数据路径，未模拟生产迁移器的跨版本账本。
