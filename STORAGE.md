# 本地存储布局

> jujin-agent 0.1.12 —— 三个根，按「丢了会不会疼」切分。
> 决策依据与踩过的坑见 `docs/refactor-state.md`；常量以 `StoragePaths` 为准。

## 一张表看懂

| 根 | 位置 | 怎么改 | 可丢？ | 装什么 |
|---|---|---|---|---|
| 私有根 | `~/.jujin-agent` | `JJ_HOME` | **否** | 配置、账户库、会话、日志、产物 |
| 程序根 | jar 所在目录 | **不可配** | 是（换一份即可） | 运行的那份代码 |
| 公开数据根 | `<程序根>/data` | `JJ_DATA` | 是（重采） | 行情、财报、因子、事件、快照 |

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
├── market/stock_info.jsonl  行业/概念标签缓存（可重建）
├── store/diagnosis/         诊断历史与记忆
├── cache/  runtime/         可丢弃
└── tui_history/             TUI 输入历史
```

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

**从仓库跑 jar / `exec:java` 时程序根是构建目录**（`jujin-agent-app/target`），公开数据根就是
`target/data` —— 必须显式 `JJ_DATA=<真实数据根>`。启动日志会给出 `APP_ROOT_IN_BUILD_DIR` 与
`DATA_ROOT_IGNORED` 两条警告，出现即表示 `JJ_DATA` 没生效。

| 库 | 装什么 | 体量级 |
|---|---|---|
| `quote.db` | `bars`（全历史不复权）、`adj_factor`、`market_context`、`daily_universe` | GB |
| `fundamental.db` | `fin_data`（季频财报） | 数十 MB |
| `factor.db` | `precomputed_factors`、`tech_indicators`（批量重算的派生值） | 17.5 GB |
| `event.db` | `news`、`announcements`（滚动 250 日） | 小 |
| `snapshot.db` | `valuation`、`margin`、`fundflow`、`consensus`、`sector_snapshot`、`sector_heat` | 小 |

命名规矩：语义变了必须换名；库名精确等于内容；不与表名重复；单数、小写、无版本号；
名字要能回答「删了会怎样」。

## 代码归属

存储相关的实现（表结构、迁移、读写、三个根）在模块 `jujin-agent-storage` 里，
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

真要把旧 H2 里的数据取出来，用 `jujin-agent-app` 测试作用域里的一次性迁移工具
（`H2ToSqliteMigrator` 等），那不是启动路径的一部分。
