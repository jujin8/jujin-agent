# H2 数据库拆分 ROI 评估：三库 → 两库/一库？

> 日期：2026-08 | 数据：实测本地 `~/.jujin-agent/store/` 真实库
> 结论：**三库是不必要的**。推荐合并为**两库**（业务库 + 回测快照库）；激进选项为一库。迁移成本低、风险可控（数据全部可再生）。
> **实施状态：2026-08 已完成（方案 A）**——precomputed 库 4 表并入主库（108,492 行因子实测迁移 + 行数校验），`PrecomputedFactorStore` 改注入主库 Database、4 处裸连接改 `db.batch`（顺带修复绕过连接池），`precomputed.mv.db` 旧文件保留可删；迁移工具 `app/src/test/.../migration/MergePrecomputedIntoMain.java`（幂等，副本验证通过后真实库执行）。验证：评分/基本面/回测端点全 200，数据层回归通过。
> **后续清理：2026-08-20 确认**——合并后主库现 6 表：`fin_data`/`precomputed_factors`/`tech_indicators`/`_migrations` + 遗留空表 `stock_daily_meta`（0 行，可 DROP）；快照库 `market.mv.db` 另含遗留 `market_context`（0 行）。本报告下述 precomputed 库独立文件及 4 表描述为迁移前状态，仅供历史参考。

---

## 一、事实基线（实测）

| 库 | 文件大小 | 表 | 行数 | 实际用途 |
|---|---|---|---|---|
| fundamentals（主库） | 23MB | `fin_data`（71,745）、`_migrations` | 7.2 万 | 基本面 L1：采集写入 + 诊断读取 |
| precomputed（预计算库） | **104MB** | `precomputed_factors`（**108,492**）、`tech_indicators`（**0**）、`stock_daily_meta`（**0**，遗留回退）、`market_context`（**0**，遗留） | 10.8 万 | 因子行数据：预计算批量写 + 评分/诊断读 |
| market（市场快照库） | 5MB | `daily_chunk`（**145**）、`market_context`（**146**） | 291 | 回测热路径：每日 1 个打包 BLOB + 回测读 |

**关键事实**：

1. **总量仅 ~132MB**——三个库加起来不如一个中型表。H2 单库 GB 级无压力，规模不是拆分的理由。
2. **daily_chunk 不是"大 BLOB"**：平均 **35KB/天**、最大 43KB、145 个交易日共 **5MB**。当初拆分注释的核心理由"按交易日打包 BLOB，独立 compact，避免与因子库互相污染"——35KB 的 BLOB 对页面缓存完全不构成污染，5MB 可整体驻留缓存。
3. **precomputed 库实际只有 1 张表**：104MB 文件装 10.8 万行因子（行宽大 + 页面碎片）；其余 3 张表（tech_indicators / stock_daily_meta / market_context）**全部 0 行**——遗留空表。
4. **`market_context` 双库同名**：market 库 146 行（真数据）+ precomputed 库 0 行（遗留）——历史重复表，合并时正好统一。
5. **写频率极低**：daily_chunk 7 个月 145 行（每日 1 行）；因子预计算定时批跑。调度串行（15:30 采集 → sync 预计算 → 17:00 评分），无并发写高峰。
6. **H2 MVStore 单写者架构**：写本来就是全局串行的——物理拆库对"写并发"零收益；MVStore 读写互不阻塞，"读并发"也零损失。
7. **PrecomputedFactorStore 混用裸连接**：构造注入池 `Database`，但内部 **4 处 `DriverManager.getConnection(dbUrl())` 绕过连接池**（审计中危项）——`dbUrl()` 派生自 jdbcUrl，合并后改一处即全部跟随。

## 二、当初拆分的理由 vs 现状

| 拆分理由（AppModule 注释/历史） | 现状验证 | 结论 |
|---|---|---|
| "按访问模式物理隔离，每库独立连接池/页面缓存" | 访问模式差异真实存在，但**规模/并发不足以支撑物理隔离**；池上限 3×20=60，实际并行 <20 | 理由弱化 |
| "回测热数据按交易日打包 BLOB，独立 compact，避免与因子库互相污染" | chunk 平均 35KB、总量 5MB——不构成缓存污染；独立 compact 对 5MB 库无意义 | **理由不成立** |
| "独立崩溃域"（隐含） | 数据全部**可再生**：因子可重算（FactorPrecomputeService）、基本面可重采、chunk 可从 KlineStore 重建（已有 MarketDailyMigrator 迁移工具先例） | 微弱 |

## 三、方案对比与 ROI

### 方案 0：保持三库（现状）

- 成本（持续）：3 份池配置/文档、2 套 NamedDatabase/jdbcUrl 派生、3 个 AUTO_SERVER TCP 端口、备份/查看/排障 ×3 文件、双硬编码修复史（PrecomputedFactorStore.jdbcUrl vs AppModule 曾双处 user.home）
- 收益：无实质性性能/隔离收益（见上表）
- **ROI：负**（纯维护税）

### 方案 A：两库（推荐）——业务库 + 回测快照库

```
store/agent.mv.db        fin_data + precomputed_factors + tech_indicators（+ 遗留空表）
store/market.mv.db       daily_chunk + market_context（保持独立）
```

- 合并对象：`precomputed_factors` 108,492 行迁入主库（与 fin_data 同质：常规行数据、索引查询、批量写）
- market 保留独立的理由：**"回测快照"可独立归档/重建语义**——删 `market.mv.db` 即可整体重建，不影响业务库；`market_context` 表名冲突顺势统一（保留 market 库 146 行真数据）
- 收益：
  - 代码：AppModule 删 1 套 NamedDatabase 注册 + 池配置（约 -30 行）；删 `PrecomputedFactorStore.jdbcUrl` 派生
  - **顺带修复**：PrecomputedFactorStore 4 处裸连接改为注入共享 `Database`（消除"批量写绕过连接池"中危项 + 配置漂移面）
  - 运维：2 文件备份；AUTO_SERVER 2 端口；池上限 60→40
- 成本（一次性）：迁移脚本（H2 直连复制 10.8 万行，约 1 分钟）+ 回归验证（存储测试 + 回测冒烟）+ 文档
- 风险：**低**——数据可再生（重算/重采/重建）；回滚 = 保留旧 `precomputed.mv.db` 文件切换路径
- **ROI：正**（一次性 ~0.5-1 人日，持续省维护税）

### 方案 B：一库（激进）

```
store/agent.mv.db        fin_data + precomputed_factors + tech_indicators + daily_chunk + market_context
```

- 增量收益：再少 1 个文件/端口/池；配置单份
- 增量成本：迁移面 3 文件全动；失去"回测快照独立重建"语义（删库重建会连带业务数据，而 fin_data 重采成本高于 chunk 重建）；单库 compact 时全库短暂锁（132MB 秒级，可忽略）
- **ROI：中性偏正，但增量收益小、风险面大**——不推荐作为首选

## 四、推荐

**方案 A（两库）**：合并 fundamentals + precomputed 为业务库，market 保持独立。

- 保留唯一有价值的隔离语义（回测快照可独立重建/归档）
- 消除无意义的拆分（两个行数据表库）
- 顺带修复 PrecomputedFactorStore 绕过连接池问题
- 迁移面最小（只动 10.8 万行因子表），风险最低

## 五、迁移要点（若实施）

1. 备份 `~/.jujin-agent/store/*.mv.db`（cp 即可，应用停止时）
2. 迁移脚本：连两库，`CREATE TABLE precomputed_factors AS SELECT ...` + 重建索引（`(code, as_of)` 主键 + `as_of` 索引），校验行数/抽样
3. `PrecomputedFactorStore`：`dbUrl()` 改为返回主库 URL 或直接改用注入的 `Database`（删除 4 处裸连接）
4. AppModule：删 `NamedDatabase("precomputed")` 注册与池配置；`DatabaseHub.get("precomputed")` → 主库
5. 验证：`mvn test`（KlineStore/MarketDailyStore 不受影响）+ 启动冒烟（评分/诊断端点读因子正常）
6. 文档：CLAUDE.md 持久化段、docs/configuration.md §4.2、architecture-review.md 同步

> 注意：`tech_indicators`/`stock_daily_meta`/`market_context`（precomputed 库）为 0 行遗留表——`stock_daily_meta` 有"仅回退读取"代码引用，DDL 带上（无数据无负担），其余可带可不带。
