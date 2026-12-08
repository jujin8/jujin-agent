# 架构评估（2026-11-10）

> 基于实测：模块行数、包清单、pom 依赖边、跨模块引用面。不是凭印象写的。
> 结论会直接变成动作，所以每条都带可复现的判据。
> 上一轮重构的进度与决策记录在 `docs/refactor-state.md`，本文只做**评估与目标设计**。

## 0. 一句话结论

**骨架是对的；病在三处边界按"层名"而不是"变更理由"切，另有一处拆分只做了一半。**

| 判断 | 证据 |
|---|---|
| 依赖单向、无环、有守卫、有反向验证 | 依赖图见 §1；五道守卫绑 `verify`；1271 个测试 |
| `data` 已成 god module | 18.6k 行 / 121 文件 / 17 包，占全仓 24%；四类互不相干的变更理由 |
| `data-storage` 拆了模块没拆命名空间 | 237 个模块外文件经 `com.jujin.agent.market.*` 引用它，工具与人都分不清归属 |
| `runtime` 是 32 类平铺 | 与已治好的 `assess` 根包同一种病 |
| 技术指标数学困在 `data` | `quant`/`assess` 为几个纯函数依赖整个采集层 |
| 会话关注点三处分散 | 存储 `data.session` / 推送 `harness.session` / 协议 `runtime.SessionEventType` |

## 1. 现状测量

| 模块 | main 文件 | main 行数 | 占比 | 依赖（实测 pom） |
|---|---|---|---|---|
| `data` | 121 | 18,599 | 24% | storage, runtime |
| `quant` | 85 | 14,609 | 19% | data |
| `assess` | 88 | 12,433 | 16% | data, runtime |
| `storage`（原 data-storage） | 86 | 9,512 | 12% | 无 |
| `app` | 62 | 8,947 | 12% | 全部 |
| `abilities` | 24 | 4,916 | 6% | runtime, data, quant, assess |
| `runtime` | 32 | 3,082 | 4% | 无 |
| `harness` | 12 | 2,175 | 3% | runtime, data, assess(test), abilities(test) |
| `cli` | 8 | 1,943 | 3% | 无 |
| **合计** | **518** | **76,216** | | |

依赖图（箭头 = 依赖）：

```
runtime ──┐
storage ──┴──> data ──> quant ──┐
             │        assess ───┼──> abilities ──> harness ──> app
             └──────────────────┘                              cli（纯 HTTP）
```

## 2. 做对了什么（重构里别弄丢）

1. **单向依赖 + 可执行的断言**。五道守卫的价值不在"能抓错"，在"绑在 `verify` 上且每条都反向验证过"。
   这条纪律比任何模块划分都值钱。
2. **`assess` 的四层**（`graph → node/engine → core`），是唯一一批按"变更理由"切干净的模块。
3. **`harness` 对工具是弱依赖**：生产不依赖 `abilities`（只有 test scope），能力池由 `app` 注入。
   这是 cindy 的做法 —— 执行骨架不认识具体工具，只认端口。**该推广，而不是被"补依赖"抹平。**
4. **存储三根**（私有 / 程序 / 公开数据）与"账户是分区不是过滤"，是难得一次把运营问题在设计期解决掉。

## 3. 问题一：`data` 是事实上的 god module

| 包 | 文件 | 行 | 变更理由 |
|---|---|---|---|
| `client`(36) + `adapter`(20) + `collect`(9) + `derive`(7) | 72 | ~9.5k | **上游 API 改版** |
| `store`(9) + `service`(4) + `gateway`(2) | 15 | ~2.4k | 缓存与行情编排 |
| `session`(3) | 3 | 928 | **平台状态**（会话事件持久化） |
| `account`(3) | 3 | 543 | **账户私有数据** |
| `web`(9) | 9 | 1.3k | **工具机制**（网页抓取 / 文档 / 报告 / 收件箱） |
| `indicator`(4) | 4 | 937 | **纯数学**（零 IO） |

四类变更理由挤在一个 artifact 里，后果可测：

- `harness` 主源码对 `data` 的全部依赖只有 **13 处**：`SessionStore`(7)、`SessionRecorder`(2)、
  `AccountContext`(2)、`Market`(1)、`SessionStore.QueuedItem`(1)。为了写会话事件，
  把 36 个 HTTP 客户端与 20 个数据源适配器拖上了编译路径。
- `abilities` 用 `data.web` 的 7 个文件实现网页/文档工具 —— **工具的机制放在工具外面**，
  于是"改一个抓取器"要动的是 `data`。
- 21 个数据源适配器任何一个改版，`quant`/`assess`/`abilities`/`harness` 全部重编译。

**根因是"数据域"这种按层命名的模块**：它不是一个变更理由，只是"和行情有关的东西"。

## 4. 问题二：`data-storage` 的拆分只做了一半

拆模块的收益是"编译边界 + 依赖可断言"。这次没拿到第二项：

```
com.jujin.agent.market.db.*        → jujin-agent-storage
com.jujin.agent.market.session.*   → jujin-agent-market      ← 同一个前缀，两个模块
com.jujin.agent.market.Market      → jujin-agent-storage
com.jujin.agent.market.MarketQuote → jujin-agent-market
```

`harness` 里这两行 import，谁也看不出分属两个 Maven 模块：

```java
import com.jujin.agent.market.Market;                // storage
import com.jujin.agent.market.session.SessionStore;  // data
```

连带后果：`check-deps.sh` 必须把 `data-storage` 从 `MODULES` 里剔除（否则它把自己判成
"引用了 data 未声明"），**30 个 port + 28 个 db 类的跨模块引用从此完全在守卫视野之外**。

不是理论问题：`app` **51 个文件**、`quant` 23 个、`assess` 19 个、`abilities` 20 个
在用 storage 的类，而断言只看得见"它们用了 data"。

## 5. 问题三：`runtime` 里的四簇

| 簇 | 类 |
|---|---|
| 循环 | `AgentLoop`(546 行)、`AgentBudget`、`AgentTurn`、`AgentModel`、`AgentMessage`、`AgentEvent`、`StopReason` |
| 工具协议 | `Tool`、`ToolSpec`、`ToolPolicy`、`ToolRegistry`、`Ability`、`AbilityContext`、`ToolCallAccumulator`、`CostTier`、`Sensitivity`、`ApprovalPolicy` |
| 上下文 | `ContextPolicy`、`ContextCompressor`、`ContextDigest`、`DigestSupport`、`KeyFacts` |
| 事件协议 | `EventProtocol`、`EventGroup`、`SessionEventType`、`SessionEventNormalizer`、`RunSink`、`LlmStreamParser`、`SteerNote` |

与 `assess` 根包当初一模一样（35 个平铺类 → 4 层）。**同一套判据应当一以贯之**，
否则"分层"就成了只对 assess 生效的特例。

顺带一个真·重名：`runtime.AgentTurn`（41 行，模型的一次响应）与
`harness.loop.AgentTurn`（300 行，一轮执行）—— 两个不同的东西同名。

## 6. 与 solon / cindy 对照

**solon**：核心零依赖；扩展按**能力**切（`solon-web`/`solon-data`/`solon-net`），不按层切；
模块名即能力名；依赖严格单向；每个模块可独立使用。判据不是"模块多大"，而是"**改它的理由是不是一个**"。

→ 我们：`runtime` 对标 core（对）；`storage` 对标 storage（对，但命名要独立）；
`data` 是**按领域名堆起来的模块**，solon 会把其中的 `net`（客户端/适配器）、`data`（缓存与编排）、
`web`（抓取文档）分开 —— 它们没有任何共同的变更理由。

**cindy**：平台与能力包分离 —— 能力包声明工具与数据需求，**通过 host 提供的服务（fs/fetch/agent）
工作，不直接依赖 host 实现**。

→ 我们：`abilities` 是能力包层，现已不再从 `data` 取抓取/文档实现，改为依赖叶子模块 `content`。
若将来要反转成端口，**端口应定义在 `abilities`（消费者定义接口）**，不经 `runtime`——
那里是循环原语，不认识领域。当前推迟的理由见 `refactor-state.md` 的 P3 段。
这正是 `harness` 已在做的（弱依赖工具），只是 `abilities`→平台服务这一侧还没做。

## 7. 目标架构

```
runtime        core / tool / context / event      ← 分包，不改依赖
storage        com.jujin.agent.storage.*          ← 命名空间独立、模块名同步
market         原 data 的 client/adapter/collect/derive/service/store/gateway/spi/health/index
session        会话事件持久化 + AccountContext      ← 从 data 切出
documents      网页抓取 / 文档 / 报告 / 收件箱       ← 从 data 切出（data.web）
indicators     技术指标计算（零 IO）                ← 从 data 切出（data.indicator）
quant          ← market, numeric, storage
assess         ← market, numeric, session?, storage
abilities      ← runtime, market, quant, assess, documents
harness        ← runtime, session, abilities
app            ← 全部 + web / scheduler
cli            ← 纯 HTTP
```

目标仍是**单向链**：`runtime/storage/indicators → market/session → quant/assess → abilities → harness → app`。

## 8. 迁移顺序

| 优先级 | 动作 | 收益 | 成本 | 风险 |
|---|---|---|---|---|
| **P0 ✅ 已完成 2026-11-10** | 包名 `com.jujin.agent.market.*` → `com.jujin.agent.storage.*`；模块名 `jujin-agent-market-storage` → `jujin-agent-storage`；把它加回 `check-deps` 的 `MODULES` | 237 个跨模块引用重新可审计；同一包名不再跨两个模块；模块名 = 根包名的规律恢复 | 237 文件包名 + 4 个 pom + 守卫脚本 + 文档 | **低**（与 assess 改名同型，已验证零持久化风险） |
| **P1 ✅ 已完成 2026-11-10** | `runtime` 分 5 子包（`core`/`tool`/`context`/`event`/`loop`，`ToolSpec` 与 `ToolCallAccumulator` 的落位见 refactor-state）；`harness.loop.AgentTurn` → `TurnExecution` | 32 类平铺 → 4 层；消歧 | 32 文件 + 引用 | 低 |
| **P2 ✅ 已完成 2026-11-10** | 切出 `session`（`jujin-agent-session`，自带 `SessionModule`） | `harness` 编译路径里的 `data` 降为 test scope；`data` 不再依赖 `runtime` | 27 文件 + IoC 装配 | 中 |
| **P3 ✅ 模块切分完成 2026-11-10**（端口按测量推迟） | 切出 `content`（原计划名 `documents`，因 WebFetcher/SsrfGuard 不是"文档"而改名）；端口**未做**——实测要搬 6 个 record、而实现只有一个，触发条件见 refactor-state | 工具机制独立成叶子模块；`abilities` 不再从 `data` 取这些实现 | 11 文件 | 中 |
| **P4 ✅ 已完成 2026-11-10** | 切出 `indicators`（原计划叫 `numeric`，按「名字精确等于内容」改名） | 指标成为 `data`/`quant`/`assess` 共享的叶子模块；注意 `quant`/`assess` 对 `data` 的依赖仍在 | 4 文件 + 引用 | 低 |
| **P5 ✅ 已完成 2026-11-10** | `data` → `market` 收尾改名（模块 + 包） | 名字说清它是什么；顺带发现并修好两条早已静默失效的断言（schema 路径、契约面正则） | 131 文件 + 81 模块外文件 | 低 |

**为什么从 P0 开始**：不改语义、不碰装配、不动数据，却能把 237 文件的审计盲区补上。
后面每一步的依赖断言才有意义 —— 现在 `quant` 用了 `storage` 的类，守卫看不见，
等于后面几步都缺一层保险。

**每一步的共同验收**（不允许"改完看着没问题"）：

1. `mvn -o -DskipFrontend=true clean verify` BUILD SUCCESS，1271 个测试不减少；
2. 五道守卫全绿，且**受影响的守卫要反向验证**（造一次违规，确认它会红）；
3. 依赖边有变化时，`check-deps` 的输出要能解释这次变化。

## 9. 明确不建议做的

- **不要上 JPMS**：收益（更强封装）远小于成本（模块路径、反射、三方库兼容）。已有模块 + 守卫。
- **不要把 `app` 拆成 `web` + `app`**：两者共享同一批 handler 与装配，`package-info` 里那条理由仍成立。
- **不要为了对齐 solon 把每个 handler 拆模块**：24 个 handler 是一个变更理由（HTTP 契约）。
- **不要在 `abilities` 与 `harness` 之间再插一层**：缺的是端口，不是层。
- **不要在只有一处消费者时提前抽端口**（`PmPrompt` 观察项的教训）。

## 10. 附：判据备忘

做这类拆分时反复用到的四条，写下来免得下次重新推导：

1. **一个模块 = 一个变更理由**，不是"一组相关的类"；
2. **模块名 = 根包名**（否则断言与 IDE 都失去判断依据）；
3. **能断言的边界才存在**：不能写成 grep/编译失败的边界，只是文档里的愿望；
4. **先反向验证守卫，再相信它**：一条从未红过的断言，等于没有。
5. **私有 store 跟消费者走，共享 store 独立成叶子**（2026-11-10 补，三条约束缺一不可）：
   - **判据是"变更理由是否相同"，不是"谁在用"** —— 消费者唯一是必要条件，不是充分条件；
   - **只许上移、不许下移**：消费者变多时走"抽独立叶子"（如 `ledger`），
     绝不能让下层反向依赖上层；私有 store 跟着消费者往上层走是安全的（如 `ScheduleStore → app`）；
   - **store 可以搬家，`schema` 不能散**：表的 DDL 永远只有一处
     （`storage/.../db/schema/*/*.sql`），这是账户库与公开库能被审计的前提。
     反过来，一个 store 有**两个及以上消费者、且分属不同层**时，它就不是私有的 ——
     `PlaybookStore` 就是这种（abilities 生成 + app 接口），所以留在 storage 并标注"共享叶子"。

## 11. 补充评估（2026-11-10）：外部搜索 provider 能否替代数据采集源

**结论：不能替代结构化数据采集，只能做文本类数据的补充与全链路兜底。** 判据是
"同一时点采两次，能不能拿到同一批数" —— 采集源能，搜索服务不能。

| 数据类别 | 适配器数 | 搜索能替吗 | 理由 |
|---|---|---|---|
| `MARKET`（K 线/行情） | 16 | **不能** | 需要全历史、逐日 OHLCV、复权因子；搜索返回网页摘要，无权威数值、无历史 |
| `CONTEXT`（板块/热点） | 11 | **不能** | 同上，且口径必须固定，否则回测基线作废 |
| `FUNDAMENTALS`（财报） | 4 | **不能** | 官方披露源有法定字段与披露日；搜索摘要不完整且无法对账 |
| `FLOW`（资金流/两融） | 3 | **不能** | 逐笔数值，搜索给的是解读文章 |
| `NEWS` / `SENTIMENT` / `POLICY` | 2 / 1 / 1 | **可补，不宜替** | 财联社/巨潮是许可源、秒级时效；搜索有索引延迟、同 query 两次结果不同、覆盖不保证 |

**但有三个真实价值**：

1. **兜底通道**：某个适配器被 CDN 封锁或改版时，搜索 + 站点配方可以让 agent 拿到
   "网页上的那个数"，且明确标注来源与置信度。这与现有"字段级源组合 + 降级优先级"
   的设计一致 —— 作为**末位兜底**，不进主链。
2. **低频一次性的问题**：策略研发期临时想知道某个行业中位数、某条政策原文 ——
   不值得为它写适配器。
3. **替代"抓页面数字"的脆弱适配器**：真有稳定的站点配方 + 解析时，抓取比逆向接口省维护；
   但要先过许可与稳定性评估。

**绝不能做的**：把搜索结果写进公开库当主源。它们不可复现、无法回填校验，
会把整条回测基线的可信度拖进"说不清"的状态。
