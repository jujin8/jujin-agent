# 迁移窗口关闭清单（2026-12-31）

> 状态：**已提前执行（2026-12-11，用户决定）**。运行时迁移代码已删除；
> 代码仓库之外的生产备份/旧数据离线迁移演练仍需在升级前执行。
> 负责人：dzb。规则来源：[`migration-window.md`](migration-window.md)。

## 0. 触发条件

- [ ] 当前日期已超过 **2026-12-31**；
- [ ] 确认不再需要支持仍停留在 0.1.x、必须靠运行时自动迁移才能启动的部署；
- [ ] 已完成 `~/.jujin-agent`、公开数据根、PostgreSQL 的备份，并验证过恢复；
- [ ] 已用离线工具在旧数据副本上完成迁移演练；
- [ ] 已在发布说明中告知：更老数据必须走离线迁移，不再随启动自动转换。

以上任一未满足，不进入删除阶段。

## 1. 要移除的运行时迁移

| 区域 | 运行时入口 / 类 | 现有测试 / 补测要求 |
|---|---|---|
| 目录布局 | `jujin-local/local-storage/.../db/LayoutMigration.java`；`AgentApp` 启动调用 | `LayoutMigrationTest`；删除后补“新布局正常启动”测试 |
| 自选 | `local-storage/.../account/WatchlistStore.java#migrateLegacyLayout` | `AccountStoreTest#legacyWatchlistLayout_isMigratedToLocalAccount` |
| 预警 | `local-storage/.../account/FileAlertStore.java#migrateLegacyOnce` | `AlertServiceAccountTest` 旧文件用例 |
| 持仓 | `local-adapters/.../quant/FilePortfolioRepository.java#migrateLegacyLayout` | 当前无直接迁移测试，删除前补 |
| 诊断 | `local-adapters/.../assess/FileDiagnosisStore.java#migrateLegacyToLocal` | 当前无直接迁移测试，删除前补 |
| 诊断记忆 | `local-adapters/.../assess/FileDiagnosisMemoryStore.java#migrateLegacyOnce` | `DiagnosisMemoriesTest` 旧目录用例 |
| 节点明细 | `local-adapters/.../assess/FileNodeDetailStore.java#migrateLegacyOnce` | `NodeDetailStoreTest#legacyGlobalCacheMovesIntoLocal` |
| 记忆文件 | `local-adapters/.../assess/MemoryFileIO.java#migrateLegacyFiles` | 删除前补旧位置/旧文件名用例 |
| 文档对象 | `engine-content/.../docs/DocumentStore.java` 旧 `documents/index.jsonl` 迁移与 repair | `DocumentStoreTest#legacy...` |
| 报告对象 | `engine-content/.../docs/ReportStore.java` 旧报告补登记 | `ReportAbilityTest#legacyReportObjectsAreIndexed` |
| 旧输出目录 | `local-storage/.../content/ContentLegacyMigration.java` + hook | `DocumentStoreTest#legacyGlobalExtractMovesIntoLocal` |
| 账户账本 | `engine-ledger/.../LegacyAccountMigration.java`；`AgentApp` 启动调用 | 当前无直接迁移测试，删除前补 |
| 云端会话 | `cloud-core/.../PostgresSessionStore.java#migrateLegacyJsonl` / `#migrateBaseEventTable` | 当前无直接迁移测试，删除前补 |
| 旧画像风格 | `engine-account/.../UserProfileCodec.java#styleOrNull` 的 `BALANCED → TREND` | 当前无直接测试，删除前补 |
| 旧数据格式 | `StockInfoIndex` 旧字段兼容；`MarketDailyStore`/回测 `latest_result.json` 等旧读取路径 | 按模块逐项 grep/测试，不要一次全删 |

注意：`UserProfileCodec` 里的 **BALANCED 风险承受度** 是现行合法值；要删的是旧投资风格值
`BALANCED → TREND` 的兼容分支，不能把风险承受度枚举一起删掉。

## 2. 必须保留

- [ ] 公开库 schema 迁移：`quote/V101__amount_wan.sql`、`quote/V102__index_volume_lots.sql`；
- [ ] 新 BFF V9 baseline：`V9__baseline.sql` 及其账本；
- [ ] 离线迁移工具：`scripts/migrate-four-db.sh`、`FourDbMigration`、`FactorArchiveMigration`、
      `FactorCompactMigration` 等；它们不是运行时自动迁移；
- [ ] fail-closed 守卫：`LegacyLayoutGuard`、`StorageWiring` 旧私有根检测。它们应在删除
      自动迁移后继续拒绝旧布局，并指向离线工具；
- [ ] `check-retired.sh` 里不依赖迁移日期、仍然有效的退场断言。

## 3. 执行顺序

### Phase 0：冻结与备份

- [ ] 打 tag / 保留当前可回滚 jar；
- [ ] 备份 `~/.jujin-agent`、`JJ_DATA`、PostgreSQL；
- [ ] 在副本上运行 `scripts/migrate-four-db.sh`，确认旧库能离线迁入新根；
- [ ] 记录旧部署升级的最后支持版本和发布日期。

### Phase 1：先写“拒绝旧布局”测试

删除自动迁移前，先让测试断言：

- [ ] 旧私有根/旧五库布局在没有离线迁移时启动失败，错误信息包含迁移命令；
- [ ] 旧账户目录、全局诊断目录、旧 `documents/index.jsonl` 不会被静默搬走；
- [ ] 旧 `cloud_session.events` JSONL 不会被启动自动拆分；
- [ ] 旧投资风格值不会静默改写。

### Phase 2：分批删除运行时迁移

建议按以下顺序，每批独立构建/测试：

- [x] 布局：删除 `LayoutMigration` 调用与类，保留 `LegacyLayoutGuard`；
- [x] 账户布局：自选、预警、持仓；
- [x] 诊断：diagnosis、memory、node-cache、MemoryFileIO；
- [x] 内容：DocumentStore 旧索引、ReportStore 旧报告、ContentLegacyMigration；
- [x] 账本：`LegacyAccountMigration`；
- [x] 云端：`PostgresSessionStore` 旧 JSONL/基表迁移；
- [x] 旧画像风格与旧数据格式读取兼容（按 grep 清单逐项）。

每批同时删除对应旧迁移测试，补新布局/拒绝旧布局测试；不要把 `LegacyLayoutGuard` 一起删掉。

### Phase 3：更新防复活

- [x] 删除 `check-retired.sh` 的日期门（窗口已关闭）；
- [x] 加静态断言：`LayoutMigration`、`migrateLegacyLayout`、`migrateLegacyOnce`、
      `migrateLegacyJsonl`、`LegacyAccountMigration`、`ContentLegacyMigration` 等运行时迁移符号不得复活；
- [ ] 不要用过于宽泛的 `legacy` 关键词误伤离线工具、旧数据字段和历史注释；
- [ ] 更新 `docs/migration-window.md` 状态为“已关闭”，保留离线迁移说明。

### Phase 4：验收

```bash
date +%F                         # 确认已过 2026-12-31
bash scripts/check-retired.sh
mvn -o clean -DskipFrontend=true verify
bash scripts/smoke-agent.sh
```

- [ ] 全新 `JJ_HOME`/`JJ_DATA` 可启动；
- [ ] 已迁移的现存数据根可启动，功能 smoke 通过；
- [ ] 旧布局在未迁移时明确失败，并给出离线迁移命令；
- [ ] 全量测试/文档/契约守卫通过；
- [x] `grep -R "migrateLegacy"` 主代码为零（离线工具保留在独立脚本/CLI 中）。

### Phase 5：发布与回滚

- [ ] 发布说明明确“运行时自动迁移已停止”；
- [ ] 保留上一版 jar 和备份恢复路径；
- [ ] 若启动发现旧数据，停止升级，先离线迁移再启动，不临时恢复自动迁移代码；
- [ ] 观察启动日志、数据根、会话事件和账户账本。

## 4. 完成标准

- 运行时不再自动搬旧目录/旧库/旧 JSONL/旧画像值；
- 离线工具仍可迁移更老数据；
- 旧布局 fail-closed，且有可执行指引；
- `check-retired.sh` 不再依赖日期，而是静态防复活；
- 全量 verify + local/cloud smoke 通过。

未完成以上项前，不把迁移窗口标记为已关闭。


## 5. 执行记录（2026-12-11）

用户决定提前关闭，已删除运行时自动迁移并完成静态防复活：

```text
最近全量测试（2026-12-11）：3241 passed / 0 failed / 10 skipped
mvn -DskipTests verify：BUILD SUCCESS
bash scripts/check-retired.sh：通过
```

本轮未执行生产数据备份和真实旧部署的离线迁移演练；这两项仍是升级旧 0.1.x 数据前的
运维动作，不是代码构建步骤。旧数据必须先通过离线工具迁移，再启动当前版本。
