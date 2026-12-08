# 本地存储布局

> jujin-agent 0.1.12 —— 三个根，按「丢了会不会疼」切分。
> 决策依据与踩过的坑见 `docs/refactor-state.md`；常量以 `StoragePaths` 为准。

## 一张表看懂

| 根 | 位置 | 怎么改 | 可丢？ | 装什么 |
|---|---|---|---|---|
| 私有根 | `~/.jujin-agent` | `JJ_HOME` | **否** | 配置、账户库、会话、日志、产物 |
| 程序根 | jar 所在目录 | **不可配** | 是（换一份即可） | 运行的那份代码 |
| 公开数据根 | `<程序根>/data`（单机包：`<安装目录>/data`） | `JJ_DATA` | 是（重采） | 行情、财报、因子、事件、快照 |

启动第一行日志把决定说清楚，排查路径问题先看它：

```
[layout] home=/Users/me/.jujin-agent (DEFAULT_HOME) app=/opt/jujin-agent data=/opt/jujin-agent/data (APP_DATA)
```

## 私有根 `~/.jujin-agent`

```
~/.jujin-agent/
├── config.json              唯一机器配置（LLM key / 端口 / 调度参数）
├── accounts/
│   ├── accounts.json        账户列表 + 当前账户（状态，不是配置）
│   └── local/               每个账户一个分区（accountId 过合法性校验，防 ../ 穿越）
│       ├── account.db       账户库：决策账本、归因、排期、角色裁决…
│       ├── sessions/<id>/   events.jsonl（会话事件流）+ meta.json
│       ├── diagnosis/       memory/（每只票的判断史）+ history/ + index/
│       ├── agent-memory/    memory.json —— **对话 agent 对用户本人的长期记忆**
│       ├── profile.json     投资画像（风险/期限/风格/资金/单笔上限）
│       ├── alerts.json      价格预警
│       └── watchlist/cn.json
├── logs/                    agent.log、scheduler.log、backtest-<策略>-<runId>.log
├── outputs/                 backtest/（结果 + log.jsonl）、extract/（网页正文）、reports/
├── store/diagnosis/         诊断历史与记忆（不可丢）
├── runtime/                 可丢弃
└── tui_history/             TUI 输入历史
```

旧版本可能遗留 `market/`、`cache/`、`diagnosis/` 等目录，早期单机包也用过私有根下的
`bin/`；新安装不再创建这些目录（源码/uber-jar 部署的 `bin/` 只放 jar），程序也不会
自动删除它们。

**为什么固定不随版本改名**：改名会让「备份哪一棵树」变成一道追忆题；照旧文档改过名的机器
会拿到一个空私有根，而账户库还躺在旧名字下。万一发现 `~/.jujin8`（曾计划的改名），
程序**拒绝启动**并给出 `mv` 命令，而不是在它旁边新建一套空账户。

## 程序根：jar 在哪就在哪

| 启动形态 | 程序根 |
|---|---|
| `<dir>/jujin-agent.jar` | `<dir>` |
| `<app>/versions/<ver>/jujin-agent.jar` | `<app>`（公开数据必须跨版本存活） |
| `<app>/current -> versions/<ver>` 再启动 | `<app>`（先解开符号链接） |
| 不是从 jar 跑（IDE / classes） | 当前工作目录 |

没有 `JJ_APP`：程序根配错等于数据落错地方，所以不给配。要固定数据位置就用 `JJ_DATA`。

## 公开数据根

规则（默认自包含，显式指定优先）：

1. 设了 `JJ_DATA` → 用它
2. 否则 `<程序根>/data` **已初始化** → 用它
3. 都没有 → 就地初始化 `<程序根>/data`

**「已初始化」= 有 `.jujin-data-root` marker 或至少一个公开库文件。只有目录的空壳不算数** ——
否则「数据根存在吗」永远为真，真实数据会被一个空目录挡在门外，然后触发重采。

单机绿色包的 `<安装目录>/data` 为空时，显式 `JJ_DATA` 仍然优先（空目录不会挡住
`JJ_DATA`），适合用测试数据根跑 agent；启动器输出、`status`、`help` 都会说明
这次数据根的来源。

### 不同部署形态下的位置

| 形态 | 程序根 | 公开数据根 |
|---|---|---|
| 单机绿色包 `local_dist` | `<安装目录>/bin`（jar 在这里） | `<安装目录>/data`（启动器显式设置 `JJ_DATA`） |
| 源码 / uber-jar 部署（`~/.jujin-agent/bin/jujin-agent.jar`） | `~/.jujin-agent/bin` | `~/.jujin-agent/bin/data` |
| 从仓库跑 jar / `exec:java` | `jujin-local/local-app/target`（构建目录） | `target/data` —— 必须显式 `JJ_DATA=<真实数据根>` |

单机绿色包把代码（`bin/`）和数据（`data/`）分开放，整个目录可原地升级：只替换
`bin/`（及可选 `runtime/`），`data/` 与私有根 `~/.jujin-agent` 都保留。启动器解析数据根的
优先级是：显式 `JJ_DATA` → 已初始化的 `<安装目录>/data` → 已初始化的
`~/.jujin-agent/data`（旧包遗留）→ `<安装目录>/data`。所以旧包升级后不会突然看不见数据。

**从仓库跑 jar / `exec:java` 时程序根是构建目录**，公开数据根就是
`target/data` —— 启动日志会给出 `APP_ROOT_IN_BUILD_DIR` 与
`DATA_ROOT_IGNORED` 两条警告，出现即表示 `JJ_DATA` 没生效。

| 库 | 装什么 | 体量级 |
|---|---|---|
| `quote.db` | `bars`（全历史不复权；volume=手、amt=万元）、`adj_factor`、`market_context`、`daily_universe` | GB |
| `reference.db` | `fin_data`（季频财报）、`news`/`announcements`（滚动 250 日）、`valuation`/`margin`/`fundflow`/`consensus`/`sector_*`；**同时是 freeway 主库** | 数十 MB |
| `factor.db` | `precomputed_factors`(+`_v2`)、`tech_indicators`(+`_v2`)、`factor_key_catalog`（批量重算的派生值；v2 为紧凑二进制，**默认写 v2**，json 仅旧库/回滚） | 17.5 GB |
| `factor-archive/factor-YYYY.db` | **每年一个只读分区**（仅 v2 表 + catalog）+ `manifest.json` 清单；活动 `factor.db` 只保留最近 `factor.archive.keep-years`（默认 2）年 | 每年百 MB 级 |

> factor 物理上是"活动库 + 按年归档分区"（逻辑仍是 1 个 factor 库）：读取按 `as_of` 年份路由，
> 活动库优先；写路径只写活动库。手工轮转：`scripts/archive-factor-db.sh`（副本上 compact + archive + verify）。
> 运行中也可让 agent 调 `archive_factor`（默认 dry_run 只检查；执行时持有因子库写锁，
> 期间 store 读写等待；条件不满足则维持现状）。
>
> 2026-11 四库布局：原 `fundamental.db` / `event.db` / `snapshot.db` 已合并为 `reference.db`
> （旧文件只用于"检测到旧布局就拒绝启动"）。整体布局 = **account + quote + reference + factor**。
> 旧数据根请用 `scripts/migrate-four-db.sh` 在副本上迁移（源目录只读）。

命名规矩：语义变了必须换名；库名精确等于内容；不与表名重复；单数、小写、无版本号；
名字要能回答「删了会怎样」。

## 代码归属

存储相关的实现（表结构、迁移、读写、三个根）在模块 `jujin-local-storage` 里，
包名 `com.jujin.agent.storage.*`（`db` / `port` / `model` / `StoragePaths` 等）。
2026-11-10 之前它与 `data` 共用 `com.jujin.agent.market.*` 前缀（拆包未拆命名空间），
导致依赖断言对它失明；现在命名空间独立，`check-deps.sh` 能正常管住它。
上层的 `jujin-agent-market` 只装数据源协议、衍生计算、采集编排与适配器。

为什么这样切：改一张表 / 改一次布局的理由，与被上游 API 改版驱动的客户端代码完全不同；
把它们放在一个 27k 行的 artifact 里，读失败的语义（catch / 空值 / 默认值）没有任何可审计的边界。

## 三条硬约束

- **账户是分区，不是过滤**：切账户即换路径，结构上不可能看到别人的持仓
- **公开库禁含 `account_id`**：一旦出现，说明账户维度漏进了公开层
- **公开库写入必须幂等**：带键 upsert 或整表重建；无键追加会让重采一次脏一次且不报错

## 历史

旧布局（`market/kline/*.bin` 文件树、`store/*.mv.db` H2、三根分离）已全部退役。

`LayoutMigration` 对这两类旧数据的处理**不一样**，别混：

- `market/`（`.bin` 文件树）：**搬**进新的公开数据根，之后不再触发；
- `store/market.db`、`store/fundamentals.db`（H2 库）：**不搬也不读**，只打一条 WARN
  说"已被五库布局取代，确认无用后可删除"。搬过去没有任何消费者，连
  `DataRootProbe.isInitialized` 都不认它们，等于把垃圾换个地方放。

真要把旧 H2 里的数据取出来，用 `jujin-local-app` 测试作用域里的一次性迁移工具
（`H2ToSqliteMigrator` 等），那不是启动路径的一部分。
