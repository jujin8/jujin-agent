# 信息获取的整体设计（2026-11-11）

> 触发：接搜索 provider 时发现"每接一个源就要改一次工具"，且 RAG 该放哪没有答案。
> 本文给出**来源 / 取用 / 证据**三条正交轴、统一契约、DeepSeek 接入方式与落地顺序。

## 0. 现状：四套取数 API，四种失败语义

| 现在的东西 | 位置 | 取什么 | 失败怎么说 |
|---|---|---|---|
| `WebSearch` + provider | `content/search` | 搜索引擎 | `SearchResult.failed + note` |
| `WebFetcher` + `SiteRegistry` | `content/fetch`、`content/search` | 整页正文 | 抛异常 / 返回 HTTP 码 |
| `NewsClient` + `SearchRouter` | `market/client`、`assess/core` | 财经新闻 | 返回空列表（**会退化成"网上没有"**） |
| `DataSpec` + `TopicDataResolver` | `market/spi`、`market/store` | 行情/财务/资金 | 空列表 + 各自的 warn |
| `DocumentStore` + `DocSearchStore` | `content/docs` | 已抓语料 | `Result(failed, note)` |
| `DiagnosisMemories` | `assess/store` | 历史诊断/复盘 | 空串 |

同一个问题（"这条新闻是真的吗"）可能要走三套 API，失败语义各不相同，缓存口径也各不相同。
**先把这些东西收敛到一个契约上，再谈 RAG 和 DeepSeek。**

## 1. 结论先行：三条轴，来源只有两类

1. **来源（Source）** —— 只有两类：
   - **Web**：公网内容（搜索索引、页面、公告、新闻）；
   - **Local**：我们自己存下来的东西（行情库、已物化页面、报告、记忆、复盘）。
2. **取用方式（Retrieval）** —— 结构化查询 / 关键词检索 / 整页抓取 / **语义检索（RAG）**。
3. **证据（Evidence）** —— 真正进入模型的最小单元：带出处、带日期、带抓取时间的一段文本。

**RAG 不是第三类来源，它是第 2 轴的一种取用方式。** 它可以跑在任何一类来源上：

- Web 抓回来的页面 → `materialize` 进 `DocumentStore` → 对它做检索 = RAG；
- 本地报告 / 记忆 / 复盘 → 对它们做检索 = RAG。

所以 RAG 的落点是 **`Corpus` + `Retriever`**，不是 `Source`。把 RAG 当"第三类数据源"会立刻
长出第二套缓存、第二套 asOf 过滤、第二套失败语义 —— 与 §0 的问题同型。

## 2. 统一契约

```java
/** 一个"能取到证据"的东西。实现可以是 web 搜索、抓页、行情库、本地语料或记忆。 */
public interface EvidenceSource {
    String id();                  // "web:search:tavily" / "web:fetch" / "local:docs" / "market:kline"
    SourceKind kind();            // WEB | LOCAL
    RetrievalMode mode();         // STRUCTURED | KEYWORD | FETCH | VECTOR
    Sensitivity sensitivity();    // READ | NETWORK（交给现有 ToolGate）
    CostTier cost();              // FREE | CHEAP | HEAVY（LLM 成本档，不是现金成本）
    Readiness readiness();        // READY / NOT_CONFIGURED(note) —— 绝不静默
    EvidenceResult retrieve(EvidenceQuery q, EvidenceScope scope);
}

public record EvidenceQuery(String text, Map<String, String> structured, int limit) {}

/** 一次取用的上下文：谁在问、哪只票、截止到哪天、为什么问。 */
public record EvidenceScope(String accountId, Market market, LocalDate asOf, String purpose) {}

public record Evidence(
    String sourceId, String title, String uri,
    String text,            // 已清洗的正文/摘要
    LocalDate dated,        // 内容自身日期（不知道就是 null，不编）
    Instant fetchedAt,      // 我们什么时候拿到的
    Double score, String authority, boolean truncated, String note) {}

public record EvidenceResult(List<Evidence> items, Status status, String note) {}

public enum Status { OK, EMPTY, NOT_CONFIGURED, AUTH, RATE_LIMIT, BLOCKED, TIMEOUT, BAD_RESPONSE }
```

四条不变量（都由契约强制，而不是各实现自觉）：

1. **失败必须分类**：`EMPTY`（真没有）≠ `NOT_CONFIGURED`（没接）≠ `AUTH`/`RATE_LIMIT`（我们的问题）。
   本项目已经在这一条上栽过两次（拒答当解析失败、静默空当"网上没有"）。
2. **每条证据带 `uri` + `dated` + `fetchedAt`**：进 prompt 时编号 `[E1]`，模型引用编号而不是 URL；
   报告末尾列来源，`doc_search` 能用 `uri` 复核。
3. **`asOf` 前视防护在网关统一做**：`dated > asOf` 一律丢弃。回测/历史模式不许看到"未来"，
   这条不能指望每个 source 自己记得。
4. **缓存键显式**：`(sourceId, query, asOf)` + 各自的 TTL。今天 `TopicDataResolver` 用 `Freshness`
   枚举、`SearchRouter` 用分钟 TTL —— 收敛后前者保留（行情），后者挂到 source 上。

## 3. 两类来源的落地映射（现有实现 → 契约，不搬代码）

| 契约实现 | 包装的现有东西 | kind / mode | 备注 |
|---|---|---|---|
| `WebSearchSource` | `WebSearch` + providers | WEB / KEYWORD | provider 换掉不动上层 |
| `WebFetchSource` | `WebFetcher`（+ `SiteRegistry` 配方） | WEB / FETCH | 配方 = `structured` 参数 |
| `NewsSource` | `NewsClient` + `SearchRouter` | WEB / KEYWORD | 补 `asOf` 过滤与空结果分类 |
| ~~`AnnouncementSource`~~ | `AnnouncementsTopicCache` | ~~独立源~~ | **不单开**：它就是 `market:data` 的 `topic=POLICY`（见 §11） |
| `MarketSource` | `DataSpec` + `TopicDataResolver` | LOCAL / STRUCTURED | 缓存即"本地副本"，`Freshness` 保留 |
| `LocalCorpusSource` | `DocumentStore` + `DocSearchStore` | LOCAL / KEYWORD | 明天换向量 = 实现换，契约不动 |
| `MemorySource` | `DiagnosisMemories` + `ReportStore` | LOCAL / KEYWORD | 记忆作用域（turn/session/account）在 `scope` 里 |

**上游只认 `EvidenceSource`**：分析师节点、PM agent、DAG 节点、批次/回测都走同一个 `retrieve`。
今天"谁用哪套 API"的差异（分析师用 `DataSpec`、经理用 `NewsClient`、PM 用 `WebAbility`）随之消失。

## 4. RAG 怎么归：Corpus + Retriever，藏在一个 `LocalCorpusSource` 后面

```
Corpus（语料）                        Retriever（检索算法）              EvidenceSource
├─ WebCorpus   = materialize 的网页   ├─ LexicalRetriever（今天：关键字）  → local:docs
├─ ReportCorpus= 落盘报告/复盘        ├─ VectorRetriever（将来：embedding）→ local:docs:vector
└─ MemoryCorpus= 历史诊断记忆         └─ HybridRetriever（关键字+向量融合）→ local:docs:hybrid
```

- **对外只有 `LocalCorpusSource` 一个实现**；换检索算法不动调用方、不动工具、不动缓存。
- **索引必须可重建**：`reindex(corpus, asOf)`；每条命中保留 `docId`（已有 `DocumentStore.SourceRef.id`），
  便于"这条结论出自哪份材料"的人工复核。
- **什么时候上向量**（触发条件，不是日程）：语料篇数 > 2000，或同一查询的关键字召回失败率 > 20%
  （用 `DocSearchStore` 的 `failed/empty` 统计做基线）。在此之前向量库只是多一个依赖和一份索引。
- 记忆也算语料：`DiagnosisMemories` 现在是"按角色取上下文"，收敛后它就是 `MemoryCorpus` 的一个
  partition，检索方式与报告一致（今天都是关键字）。

## 5. DeepSeek 的 Search / Fetch API 怎么接

官方（2026-10）提供了与聊天同 key 的独立接口：

- `POST https://api.deepseek.com/v1/tools/search`，Bearer 鉴权；
  入参 `query`（1–128 字符）、`count`（1–50）、`ori_question`、`localization`、`need_content`；
  返回 `title / url / snippet / summary / content / date / rerank_score / authority`；
- `POST https://api.deepseek.com/v1/tools/fetch`，一个 URL → `title` + Markdown 正文；
- 按成功请求计费，超限 429；`results: []` = 成功但没命中（**不是失败**）。

映射：

| DeepSeek | 我们这边 |
|---|---|
| `tools/search` | 新 `DeepSeekSearchProvider implements SearchProvider` → `WebSearchSource` |
| `snippet` / `summary` | `Evidence.text`（summary 长，优先用它；`snippet` 兜底） |
| `date` | `Evidence.dated`（asOf 过滤直接可用） |
| `authority` / `rerank_score` | `Evidence.authority` / `Evidence.score` |
| `tools/fetch` | `WebFetchSource` 的**第二条通道**（按配置选 `WebFetcher` 或 DeepSeek fetch），**不是新工具** |
| 429 / 401 / `results:[]` | `RATE_LIMIT` / `AUTH` / `EMPTY` —— 三种必须分开 |

配置：`WEBSEARCH_PROVIDER=deepseek|tavily|brave|none`（默认 `deepseek`，2026-11 起免费）
+ **搜索专用** `WEBSEARCH_API_KEY`（不读取、不复用 LLM key）；抓取默认 `deepseek`
（`WEBFETCH_PROVIDER=deepseek|local`）+ `WEBFETCH_API_KEY`。抓取在没有自己的 key 时，
仅当 LLM 网关也是 DeepSeek 官方才复用 `LLM_API_KEY`（`DeepSeekCredentials`）；
别家网关一律不复用，避免把别家 key 发给 DeepSeek。

> 实现纪律：字段名以上线后的官方文档为准，先用**桩服务**把三种失败（429/401/空结果）钉住，
> 再接真 key 跑一次。仓库里没有 DeepSeek key（当前 `LLM_BASE_URL` 指向别家），
> 因此真调用验证要等有 key 时再做。
>
> **按账户隔离（2026-11-19）**：`WEBSEARCH_API_KEY` / `WEBFETCH_API_KEY` 支持账户覆盖
> （设置页「当前账户」行，保存立即生效），未配置回落 Global；`WEBSEARCH_PROVIDER`、
> `WEBSEARCH_BASE_URL`、`WEBFETCH_PROVIDER`、`WEBFETCH_BASE_URL` 仍是全局。
> 抓取复用 LLM key 时按**账户生效的 LLM 网关**判断是否 DeepSeek 官方（账户可覆盖
> `LLM_BASE_URL`），非官方一律回退本地，不把账户 key 外发。
> `WebAbility` 把 `accountId` 放进 `EvidenceScope`，`EvidenceGateway` 按账户判就绪 ——
> 账户自己配了 key 时，全局没 key 也能用搜索；不同 key 的 provider 各自缓存。

## 6. 谁能用、花多少（与现有原则一致）

- **节点与 agent 同一套 source**：区别只在"谁决定查什么"——DAG 固定顺序取数，PM 自主决定。
- **预算**：一次诊断的 evidence 预算（调用数 + token）由 `EvidenceBudget` 记账；PM 自主花，
  超了必须说"预算用尽"，不能静默跳过（与 `run_analyst` 的 8 次预算同型）。
- **审批**：`Sensitivity.NETWORK` 走现有 `ToolGate`（无人值守：READ/NETWORK 放行，WRITE 拒绝）。
- **可见性**：evidence 账本进结果（复用 agent 模式的 `pm_consult` 事件思路），
  让"这条结论引用了哪几条证据"可查 —— 这是 RAG 上线后仍然可信的前提。

## 7. 落地顺序（每步可独立上线、可回滚）

| 步 | 内容 | 验收 |
|---|---|---|
| **P0** | 抽 `Evidence / EvidenceQuery / EvidenceResult / Status / EvidenceSource`；写 7 个适配器**包住**现有实现（不搬代码）；统一失败分类与 `asOf` 过滤 | 现有测试全绿；新增"空结果 vs 未配置 vs 限流"三分类测试；行为零变化 |
| **P1** | `DeepSeekSearchProvider`（+ fetch 通道可选）；`web_search` / `web_fetch` 工具改走契约 | 桩测三种失败 + 正常结果；真 key 跑一次（拿到时） |
| **P2** | 证据编号 `[E1]` 进 prompt；报告末尾列来源；PM 的 consulted 账本升级为 evidence 账本 | 同一次诊断能回答"这条结论引用了哪几条证据" |
| **P3** | RAG：`LocalCorpusSource` 接 `DocumentStore` + 报告/记忆；`reindex` + 索引重建测试 | 同一问题在"今天的关键字"和未来的向量下返回同一契约；`asOf` 过滤有测试 |

## 8. 明确不做

- 不做通用知识图谱；不做跨账户共享语料（账户边界已有，别开口子）。
- 不在 P3 之前引入向量库依赖 —— 收益没量化前，多一个索引就多一份漂移。
- 不把"搜索"做成工具层的特例：工具只是 source 的一个视图，`web_search` / `web_fetch` 保持
  现在的名字与入参（模型看到的契约不变）。


---

## 9. 落地状态（2026-11-11 当晚）

| 步 | 状态 | 内容 |
|---|---|---|
| P1（DeepSeek） | ✅ 完成 | `DeepSeekSearchProvider`（`/v1/tools/search`）+ `DeepSeekFetchProvider`（`/v1/tools/fetch`）+ `FetchChannel`（`WEBFETCH_PROVIDER=deepseek\|local`，默认 deepseek）。配置：`WEBSEARCH_PROVIDER` 默认 `deepseek`（2026-11 起免费）+ 搜索专用 `WEBSEARCH_API_KEY`（不复用 LLM key）；抓取默认 deepseek + `WEBFETCH_API_KEY`（LLM 也是 DeepSeek 官方时可复用 `LLM_API_KEY`，见 `DeepSeekCredentials`）。桩测覆盖 正常/空结果/401/429/5xx/解析，fetch 另测 SSRF 与 4xx |
| P0（契约） | ✅ 完成 | `storage.evidence`：`Evidence / EvidenceQuery / EvidenceScope / EvidenceResult / EvidenceSource / EvidenceStatus / SourceKind / RetrievalMode / EvidenceGateway`；`content.evidence` 三个适配器：`WebSearchSource`、`WebFetchSource`、`LocalCorpusSource`（RAG 的落点） |
| P0 余下 | ✅ 7/7（6 个源 + 1 个别名） | ✅ `MarketDataSource`（`market:data`）、`MemorySource`（`memory:diagnosis`）、`NewsSource`（`news:finance`，见 §10）；公告**不单开源**，作为 `market:data` 的 `topic=ANNOUNCEMENTS` 别名落到 `POLICY`（见 §11） |
| P1 余下 | ✅ 完成（2026-12-11） | `web_search` / `web_fetch` / `doc_search` 全部经 `EvidenceGateway`（工具名与入参不变）；检索结果统一由 `EvidenceLedger` 分配 `[E#]` |
| P2 | ✅ 完成（2026-12-11） | 工具摘要 + `evidenceId` 经 `ToolLedger` 进入下一轮 prompt；`EvidenceLedger.promptBlock` 从 `evidence` 事件恢复**跨轮证据卡片**（去重、最近最多 20 条、坏事件跳过），只作为动态 section 追加在静态 CORE 之后；citations 沿用现有引用通道 |
| P3 | ✅ 语料/检索已具备；向量检索暂不引入 | `LocalCorpusSource` 接 `DocumentStore` + `DocSearchStore`；报告经 `ReportStore` 物化为 `Kind.ARTIFACT`，`ReportAbilityTest` 已断言存档报告可被 `doc_search` 搜到；`MemorySource` 覆盖历史诊断/复盘。向量检索仍按触发条件（语料 > 2000 篇，或关键字召回失败率 > 20%）不引入 |

2026-12-11 复核：P2 的证据卡片来自会话事件流的 `evidence` 事件（`entries`：
id/title/uri/siteName/publishedAt/summary），由 `TurnContext.evidencePrompt()` 从本轮开始前的
可见历史渲染，`ChatPrompt.build(ctx, toolLedger, evidence)` 把 `[E#]` 卡片放进动态区
（context → 证据卡片 → 工具台账）；静态前缀 `ChatPrompt.CORE` 不变，提示词缓存仍命中。
编号跨轮连续，prompt 明确要求“引用外部事实时在正文标 `[E#]`，不得改写或重新编号”。

**已立的约束（有测试）**：网关统一做 asOf 前视过滤（`EvidenceGatewayTest`：未来证据被丢弃、
全被丢弃降级 EMPTY 并说明）；未就绪的 source 回 `NOT_CONFIGURED` 而不是空结果；source 抛异常
折成 `BAD_RESPONSE` 不炸调用方。适配器测试钉住"web 命中带 uri/日期""未配置与限流分类不同"
"本地语料 uri 能找回原文"。


## 10. `news:finance` 与 `web:search` 的重叠评估（2026-11-11）

**结论：不合并成一个源，但合并成一条路。**

| | `web:search` | `news:finance` |
|---|---|---|
| 形态 | WEB / KEYWORD | WEB / KEYWORD |
| 后端 | DeepSeek（2026-11 起免费，默认；无 key 时 retry 财经新闻→Bing 搜索页） | 东方财富（A 股）/ 雅虎 RSS（美港股），**免费、恒可用** |
| 覆盖 | 全网任意内容 | 只要财经新闻，但每条带日期与来源 |
| 日期 | provider 不一定给 | 一定有 |

**为什么不合并实现**：`NewsClient` 在 `market`，`WebSearch` 在 `content`。把两者塞进一个源，
要么 `content` 依赖 `market`（数据层反而在内容层之上），要么反过来把新闻客户端搬进 `content`（违反
"外部世界访问归 market"）。为一个"同一个 KB 里的两个后端"付这个代价不值。

**怎么合并**：合并**入口**，不合并实现 ——
`web_search` 的降级链：`DeepSeek 搜索 → news:finance → 抓 Bing 搜索页`（有 key 但鉴权/限流失败时不降级，直接报错）：
免费且结构化的排在抓页面之前，模型看到的是同一个工具、同一套 `[E#]` 编号、同一套失败措辞。
对使用者来说"通用搜索"与"财经新闻"不再是两条并列的路，而是一条路的两个后端。

**残留（明确记录）**：DAG 经理的 `search_news` 工具与分析师的 `SearchRouter` 仍直连 `NewsClient` ——
它们的输出格式被提示词/分析上下文依赖，迁移要先改提示词。它们与 `news:finance` 是**同源不同入口**，
不是第二个源；要收的话下一步做，不要在这次里顺手改掉格式。


## 11. 公告的定位：不是第五个源，是 POLICY 的别名（2026-11-11）

**它"跨 web/local"吗？** 表面上像：公告从巨潮抓来、落成 JSONL、再被读。但看代码就清楚 ——
`AnnouncementsTopicCache` 实现的是 `TopicCache`，`topics()` 只声明 `DataTopic.POLICY`，
读取侧就是 `TopicDataResolver` 的普通一条 topic：**它已经是"本地结构化数据"的一部分**，
只是数据的来源恰好是外网公告。

所以结论是：**不新增源**。新增一个 `announcement:*` 源等于把 `market:data` 的 POLICY 路径
再抄一遍（同样的缓存、同样的 asOf、同样的失败语义）。

实现上只加了一层**别名**：`market:data` 的 `topic` 接受 `ANNOUNCEMENTS` / `ANNOUNCEMENT` / `NOTICE`，
统一映射到 `DataTopic.POLICY`。业务语言叫"公告"，系统里它就是 POLICY —— 一个 topic，两种叫法。

**顺带的判断**：`market:data` 与 `news:finance` 的边界不是"公告 vs 新闻"，而是
**结构化 topic vs 关键词检索**：前者要求你知道要什么（KLINE/NEWS/FINANCIALS/POLICY），
后者给一串关键词让源去匹配。公告属于前者。
