# 数据迁移窗口

> 截止：**2026-12-31** | 负责人：dzb | 状态：**已关闭（2026-12-11 提前关闭）**
>
> 运行时自动迁移已删除；旧 0.1.x 数据不再随启动自动搬移，必须先使用离线工具迁移。
>
> 关闭执行步骤、删除范围、测试与防复活清单见
> [`migration-window-closeout-2026-12-31.md`](migration-window-closeout-2026-12-31.md)。

## 规则

旧数据迁移只允许作为**有截止日期的升级窗口**存在，不能变成永久启动路径。

1. 迁移窗口已提前关闭，运行时不再处理旧布局/旧库/旧会话 JSONL；旧数据由离线迁移工具处理；
2. 不得重新引入无截止日期的 `migrateLegacy*` / 旧布局回退；
3. `check-retired.sh` 已从日期门改为静态防复活断言；
4. 任何新的兼容路径都必须同时写：负责人、截止日期、验收命令、防复活断言；
5. 旧私有根 `~/.freeway-agent` **不再自动建符号链接**，必须手动迁移：

```bash
mv ~/.freeway-agent ~/.jujin-agent
# 确认账户/诊断/报告数据可见后再启动
```

## 已删除的运行时迁移点

以下自动迁移已在 2026-12-11 提前关闭时删除；旧数据只能走离线工具：

| 类别 | 位置 | 说明 |
|---|---|---|
| 旧私有根 | `StorageWiring` | 不再自动链接；检测到旧根直接拒绝启动 |
| 账户布局 | `WatchlistStore` / `FilePortfolioRepository` / `FileAlertStore` | 旧账户目录迁到新账户根 |
| 诊断存储 | `DiagnosisStore` / `FileDiagnosisMemoryStore` / `FileNodeDetailStore` | 全局旧目录迁到账户分区 |
| 文档/报告 | `DocumentStore` / `ReportStore` / `MemoryFileIO` | 旧索引、正文、记忆文件迁移 |
| 云端会话 | `PostgresSessionStore` | `cloud_session.events` JSONL 拆成事件行 |
| BFF 旧计费 | 归档的 `_archive/jujin-bff-2026-12-11` 的 `V7__retire_legacy_billing_and_alert.sql` | 删除历史 BFF 的 `bff_billing_reservation` / `bff_model_price`；合入 agent 的新 BFF schema 不含旧表，不适用 V7（演练见 `bff-v7-rehearsal-2026-12-11.md`） |
| 新 BFF schema | `jujin-bff` 的 `V9__baseline.sql` + V10+ 增量迁移 | V1–V8 已合并删除，V9 是唯一 baseline，后续变更按 `V10+` 追加（当前 V10 为回调事件 `claim_token`，V11 为退款原因与重发计数，V12 为回调事件归档表）；旧独立 BFF 的 `_migrations` schema 不会被自动迁移（见 `bff-v9-baseline-2026-12-11.md`） |
| 账户账本 | `LegacyAccountMigration` | 旧账户库迁移 |
| 旧画像值 | `UserProfileStore` | 旧 `BALANCED` 归一为 `TREND` |
| 旧数据格式 | `StockInfoIndex` / `MarketDailyStore` 等 | 旧格式读取兼容；按所属模块逐项清理 |

## 防复活

- `scripts/check-retired.sh` 在 `mvn verify` 中检查：
  - `DEEPSEEK_API_KEY` 不得重新进入主代码；
  - `StorageWiring` 不得恢复旧私有根自动链接；
  - 当前日期超过 `2026-12-31` 时直接失败，提示删除迁移代码。
- 新增迁移必须更新本文件，并在同一变更里写清截止日期。

## 验收

```bash
bash scripts/check-retired.sh
mvn -o clean -DskipFrontend=true verify
```
