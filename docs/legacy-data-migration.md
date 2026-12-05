# 旧文件数据一次性迁移

这份 Runbook 只处理旧 BFF Properties 和旧 cloud 文件对象；迁移完成后，一次性 CLI
可以从代码中删除，不需要成为长期产品能力。

## 0. 先盘点

```bash
python3 scripts/inventory-legacy-data.py \
  --bff-dir <旧 BFF 数据目录> \
  --object-root <旧对象根>
```

本机默认路径无数据时，迁移按 N/A 关闭。旧文件卷在迁移核对完成前不能删除。

## 1. 停止写入并备份

- 停 BFF 写入；如果是多副本，全部停掉；
- 备份 BFF 数据目录和对象根；
- 确认 PostgreSQL 可连接，并先做一次 PG 备份。

## 2. BFF Properties → PostgreSQL

先 dry-run：

```bash
BFF_DB_URL='jdbc:postgresql://...' \
BFF_DB_USERNAME='...' \
BFF_DB_PASSWORD='...' \
java -cp <bff-classpath> com.jujin.bff.BffLegacyImportApp \
  --bff-dir /srv/bff/data --dry-run
```

确认输出：

```text
users=... wallets=... walletTx=... bills=... topups=... refresh=...
skipped=... errors=0
```

然后正式导入（不覆盖已有行，重复执行安全）：

```bash
java -cp <bff-classpath> com.jujin.bff.BffLegacyImportApp \
  --bff-dir /srv/bff/data
```

校验：

- `bff_user` 行数与旧 `users` 一致；
- 每个钱包余额等于最后一笔 `balance_after`，流水总数一致；
- 账单/充值订单的 id、状态、金额抽样一致；
- refresh token 只导入未过期项；
- 用旧密码登录一次（密码哈希原样复制），走一笔账单/退款链路。

## 3. Cloud 文件对象 → cloud_object

先 dry-run：

```bash
java -cp <cloud-classpath> com.jujin.agent.cloud.CloudObjectFileImportApp \
  --root /mnt/jujin/objects --dry-run
```

正式导入：

```bash
java -cp <cloud-classpath> com.jujin.agent.cloud.CloudObjectFileImportApp \
  --root /mnt/jujin/objects
```

行为：

- 默认跳过 `cloud_object` 已存在的 key；
- 有 `.meta` 时校验 SHA-256 并沿用 contentType；
- 超过 `agent.object.max-bytes` 的文件失败，不写入；
- 失败项输出后修复并重跑。

校验：

- 对象数、总字节数与盘点结果一致（允许已存在 key 被跳过）；
- 随机抽样读取报告/回测结果；
- `CloudStorageStats` 的 live count/bytes 与导入报告对齐。

## 4. 切换与清理

1. 启动新 BFF，抽样登录、钱包、账单、退款；
2. Cloud 抽样读取对象；
3. 保留旧文件卷一个观察期；
4. 观察期无回滚需求后，删除旧文件/旧对象卷；
5. 删除一次性工具和对应测试（`BffLegacyImportApp`、`CloudObjectFileImportApp`、
   `CloudObjectFileImporter`、inventory 脚本），避免后续误用；
6. 更新 `docs/refactor-state.md`，记录迁移完成日期和校验结果。

## 回滚

迁移期间保留旧文件卷和 PG 备份。回滚时停新 BFF、恢复旧 PG 备份、恢复旧文件卷；
不要在同一 PG 上同时运行旧文件版和新 PG 版 BFF。
