# jujin-agent 全面代码审计报告

> 审计日期：2026-08 | 版本：v0.0.15 | 范围：9 个 Maven 模块 + 前端

> **⚠️ 架构快照**：本报告基于 2026-08 的 9 模块架构（v0.0.15）。随后已完成架构重构
> （9→6→5 模块、统一 HTTP 层、三库→两库合并、MootdxClient 新版协议适配），
> 报告中按旧模块/旧路径描述的问题请对照 `docs/architecture-review.md` 与当前代码核实。
> 其中 **LLM_BACKUP_URL 故障转移已实现**（`LlmClientDefault`），审计判断已过时；
> **KEY 残留子 key 已清理完毕**（现全部在用）。（332 个 Java 文件、约 5.1 万行）+ Vue3 前端 + 部署脚本
> 方法：6 路并行子代理逐模块逐行审计（含反编译核对 freeway 框架行为、实际运行 Java 验证关键假设）+ 主代理交叉检查（构建健康、安全模式、资源管理、配置一致性）。构建健康度：`mvn -o compile` / `mvn -o test-compile` 均通过；无硬编码密钥。
> 行号以当前工作区为准；标注「需确认」处受框架内部行为或业务语义影响。

---

## 一、高危问题（🔴）— 按主题归类

### A. 回测/因子正确性（前视偏差与失真）

| # | 问题 | 位置 |
|---|---|---|
| A1 | **择时上下文用"今天"的基准数据计算历史日期**：`computeCtx()` 里 `filtered`（按 date 过滤）是死代码，MA/回撤/择时分全部取自截至今天的全量序列，且回填写回 H2 持久污染。一次数据缺口即让整段回测的仓位决策失真 | `backtest/KlineMarketDataAccess.java:434-465` |
| A2 | **停牌股以停牌前陈旧开盘价成交**：`openPrice()` 回看 10 个交易日，停牌/退市股（当日 chunk 缺席）仍返回旧价 → 订单"成交"，止损/调仓成交价与实际脱节，且引擎 MAX_FILL_RETRY 永不触发 | `backtest/KlineMarketDataAccess.java:240-266` |
| A3 | **板块热度用"最新"快照计算历史因子**：SECTOR_HEAT/MOMENTUM_LEADERSHIP 无 asOf 参数，预计算把当天冻结的 sectorHeat 写给范围内每个历史日期（未来数据进历史因子，且破坏复现性） | `strategy/FactorEngine.java:377-403`、`SectorHeatService.java:125-225` |
| A4 | **回测模式泄漏"现在"行情**：DbKLineAdapter 未覆写 4 参 fetch（asOfDate 被忽略），K 线新鲜度判定触发 live fetch 时回测拿到 asOfDate 之后的数据 | `data-store/adapter/DbKLineAdapter.java:34-41` |
| A5 | **LLM 回测重放多处前视**：AnalystFundamentals 用 `LocalDate.now()` 取财报、CatalystHunter 注入"当前日期"、SearchRouter 按 now-7d 过滤历史新闻、ResultAssembler 结果日期恒为今天；且 HOLD 恒判赢（胜率虚高）；单股月回测 ≈600 次付费 LLM 调用，batch 可达上万次且无上限/无取消 | `analyst/`：`AnalystFundamentals.java:220`、`CatalystHunter.java:57`、`SearchRouter.java:135`、`ResultAssembler.java:57`、`DiagnosisReplayService.java:67-152` |
| A6 | **动量策略测试与重构冲突（回归保护失效）**：`MomentumStrategyTest` 4 个用例（clearAllWhenTimingZero、hardStop_disabledByDefault、rankDecline_triggered、rankFloor_triggeredAbove500）与 `9dc1324`/`ccc98b9` 重构后的行为矛盾，静态推演必挂（需确认，沙箱无法跑 Maven） | `backtest/src/test/.../trade/MomentumStrategyTest.java` |

### B. 数据损坏/崩溃

| # | 问题 | 位置 |
|---|---|---|
| B1 | **KlineStore 格式探测歧义**：44B(V1) 与 56B(V2) 最小公倍数 616 —— V1 文件恰 14/28…条时被误判 V2，读错位；写路径快路径把 V2 记录追加进 V1 文件混格式，慢路径重写覆盖历史数据 | `data-store/db/KlineStore.java:410-414,319-326` |
| B2 | **KlineStore 读路径只捕获 IOException**：读不持锁，与跨进程 `truncate` 并发时 `BufferUnderflowException`（RuntimeException）逃逸 → 上层崩溃 | `data-store/db/KlineStore.java:151-171,357-381` |
| B3 | **daily_chunk code 字段 NUL 填充 + 长码截断 + 不去重**：短码解码后 key 带 `\u0000`（实测 `strip()` 删不掉），二分/Map 永久 miss；超 6 位码静默截断碰撞；重复行破坏矩阵二分不变量 | `data-store/db/MarketDailyStore.java:284-287,311,434-444` |
| B4 | **用户画像路径遍历**：`profilesDir.resolve(userId + ".json")`，userId 来自 query/body 无校验 → 任意 `*.json` 写/读/探测（如覆盖 `~/.jujin-agent/config.json`）；框架只防路径参数穿越，不防 query/body | `app/profile/UserProfileStore.java:44,58`、`ProfileHandlers.java`、`ProfileGuidanceAgent.java:40-56` |

### C. 诊断引擎正确性

| # | 问题 | 位置 |
|---|---|---|
| C1 | **分析师单例 + 共享可变实例字段** → 并发诊断互相串扰：`currentSession/currentStore/currentInvestStyle/mySummary` 等实例字段在并发（/stream、/trend、批量重放）下把 A 股会话拼进 B 股 prompt，跨股数据污染 | `analyst/AnalystBase.java:34-39`、`AnalystPreSearch.java:29-33`、`AnalysisModule.java:151-157` |
| C2 | **PM 仓位硬上限恒为默认 VALUE 画像的 15%**：容器绑定的 InvestStyleProfile 恒为 VALUE 实例，momentum 25% 被 clamp 到 15%、quant 8% 突破 5% 上限——风格硬约束失效 | `analyst/PmDecider.java:62-67`、`AnalysisModule.java:43` |
| C3 | **同日 light/full 缓存冲突**：mode 未进指纹与缓存键，同日先 light 后 full → full 命中 light 缓存，返回无辩论/风险/观察员的浅度结果 | `analyst/DiagnosisFreshness.java:57-66`、`app/.../AnalysisCnDiagnosisHandlers.java:111-120` |
| C4 | **LLM 非 JSON 输出（含 max_tokens 截断）被当日缓存为"成功"**：`parseJsonSafely` 兜底返回 `{}` → "无分析"写进 AnalystCache 污染当日该角色所有诊断，且不重试 | `analyst/AnalystBase.java:97-114`、`LlmClientDefault.java:189-213` |

### D. 数据层采集/契约

| # | 问题 | 位置 |
|---|---|---|
| D1 | **K 线 FIRST_HIT 链被本地 DbKLineAdapter 遮蔽** → 回填永不刷新；`DataServiceImpl.getKLine` 刷新后仍返回旧数据 | `data/DataBackfillService.java:272-278`、`data/DataServiceImpl.java:119-129` |
| D2 | **DabanClient 按日 attempted 集合竞态**：并行批量时多数股票拿空打板数据，且失败当日永久污染 | `data-client/DabanClient.java:79-96` |
| D3 | **前端/CLI 与后端契约大面积错位**：约 15 个命令/页面因字段名或响应形态不匹配输出空白或失效（CLI 14 处 🔴，如回测结果、批量状态、诊断历史字段） | `jujin-agent-cli/Fa.java`、`ApiClient.java`、前端 stores/views |
| D4 | **HotStocksClient 以 UTF-8 解码同花顺 GBK 响应**（URL 声明 charset/GBK）→ 乱码（需确认） | `data-client/HotStocksClient.java:60`、`data/DefaultHttpGateway.java:38` |
| D5 | **FundamentalsClient.computeTtmEps 把负单季 EPS 钳为 0** → TTM PE 系统性失真（需确认负 EPS 是否真实亏损场景） | `data-client/FundamentalsClient.java:100-102` |

### E. 安全面

| # | 问题 | 位置 |
|---|---|---|
| E1 | **CORS 默认 `*` + 全端点零鉴权**：任意网页可跨域驱动 `POST /api/backtest/run`（重计算+写 100MB 日志）、`/api/portfolio/execute`（状态变更+全量 LLM）、`/api/precompute/reset`（清表）、读 `/api/metrics`（token 费用） | `app/AppModule.java`（框架默认 `HttpConfig.java:60-70`） |
| E2 | **全局 500 响应直出 `e.getMessage()`**：泄漏内部绝对路径、DB/SQL 片段、上游 API 错误文本；ChatAgent 还把异常消息拼进用户回复 | `app/AppModule.java:327-332`、12 个 handler 的 `error()`、`chat/ChatAgent.java:103-108` |

---

## 二、中危问题（🟠）— 按模块归纳（选列，全文见各子报告）

### 诊断引擎
- **LLM_BACKUP_URL 故障转移未实现**（配置宣称的"故障转移网关"是死配置；`LlmClientDefault.java:33,55,158-166`）
- **无 LLM 并发节流**：429/5xx 无退避、分析师重试紧循环，7 分析师并行 + 多请求并发易打满配额；06:00 反思批量 LLM 调用无限制（100 股 = 100 次调用）
- **PM/计划数值解析单点崩溃**：`Integer.parseInt`/`new BigDecimal` 在全部 ~30 次 LLM 调用之后才解析，LLM 输出 "50%"/"85.5" 直接整单失败
- **节点失败语义**：plan/trader/pm 失败 `ctx.stop()` 后仍以"成功"HOLD 返回；Manager 失败回退为整个输入 dump 进下游 prompt
- **记忆校准偏差**：HOLD 恒计"正确" → accuracyRate 虚高注入 PM 置信度校准
- **history/index 双写非事务** + appendLine 吞 IOException（磁盘满静默丢数据）+ 03:00 cleanup 任务注释声明但**从未注册**（输出/记忆文件无限增长）
- **辩论"共识提前终止"是死代码**（bull/bear 情感标签硬编码 → 相等比较永假），3 轮固定跑满
- **提示词-工具契约错位**：CatalystHunter/AnalystPolicy/AnalystLockup 的 prompt 让模型"调用工具"，实际走无 tools 的 chatStructured → 模型编造"已验证"
- **间接提示注入面**：外部新闻/历史反思原样拼入 prompt，无"视为数据、忽略指令"防御
- 7 份分析师报告在 full 模式被重复发送约 16 次（token 成本放大数倍）

### 存储/数据
- **TopicCache 默认 isFresh 恒真**：新闻/资金流/基本面缓存的 load 把 timestamp 打成 `Instant.now()` → 永不因过期触发 live fetch（新鲜度机制整体失效，需确认设计意图）
- **PrecomputedFactorStore 批量写绕过连接池 + 双硬编码 user.home**：与 IoC appDir 可漂移，测试会污染真实库
- **KlineStore 慢路径 truncate+write 非原子**：崩溃窗口文件变空（market 层可重建，故中危）
- **JsonlCacheBase roll 失败直接丢数据** + 无界队列无背压
- **FinDataStore 单行异常中断整批**（部分写入静默）；**因子以 %.2f 落库**（<0.005 的因子全变 0.00）；**null 字段写成 0**（缺数据与 0 增长不可区分）
- **TradingCalendar 假日表硬编码 2024-2027、美股仅 3 个假日**：2027 后与感恩节等判定失效
- **LimitUpCache append 读-改-写竞态** → 同日重复记录
- **TokenBucket 锁内 sleep**（HttpExecutor 全局串行点）；**DataFeed 超时取消被记为适配器失败** → 健康源被误禁用；东财限流规则注册在 NewsClient 静态块（类加载顺序耦合）；**SectorCollector 用裸 HttpURLConnection 绕过统一限流**
- **FundFlowAdapter 每只股票重取市场级北向**、QuoteService 批量行情逐股 TTM 东财调用无缓存、CailianPress/SignalDataAdapter 市场级数据逐股抓取无 TTL 缓存、UsQuoteClient 批量逐 ticker 请求、Mootdx 每取数重建 TCP 会话
- **`/api/data/backfill` 同步阻塞数小时**（HTTP 线程）；DataReadinessChecker 全市场扫描阻塞 HTTP 线程；FundamentalsRefreshService 500 并发 VT 无显式上限
- **StockInfoEnricher.persist 全文件读改写无锁**；StockInfoIndex 线性扫描 + ensureLoaded 双加载竞态；**SectorRSService `computeIfAbsent` null 不缓存**导致反复重算；TencentQuoteClient 单字段解析失败丢弃整条行情

### 回测/策略
- **cashBufferPct 死代码**：价值策略 15% 现金缓冲未生效（测试被 singleMaxPct 上限恰好掩盖）
- **加仓/减仓产生小数股**（违反 A 股整手约束），且 ADD 不检查单票上限（momentum 确认期补仓可突破 25%）
- **momentum 减半仓标记只在卖出时清除**：恢复补满后再转弱不会二次减半
- **多策略资金权重未在成交层生效**：子策略不读 ctx.availableCash()，实际等权分配
- **exitFills 按 code 键覆盖**：同日同股多笔订单（Exit+Enter）盈亏统计错乱
- **RecommendationService "昨天回退"无效**（恒指向 today.json）
- 停牌股估值长期冻结在最后收盘价计入 NAV

### App/HTTP
- **`POST /api/batch/run` 同步阻塞数分钟**（浏览器/代理 30s 超时），`DELETE /api/batch` 取消无效（标志只在评分循环后检查一次）
- **BacktestRun 无并发上限**（每请求一个完整回测 + 100MB 日志文件，可内存/磁盘双耗尽）、参数不校验（NaN/负资金/坏日期 → 500）
- **`/api/compare` codes 无数量上限**：每个 code 一次完整 LLM 诊断（2-5 分钟/次），100 个 code = 数小时 + 高额费用
- **流式诊断**：每请求自建平台线程心跳执行器（框架 SseEmitter 自带心跳，完全冗余；异常路径不 shutdown）；客户端断开后诊断继续跑完（白烧 token）
- **SSE /api/events/stream 三层心跳 + O(N²) 广播**：N 连接每 15s N 次广播 × N 队列
- **ChatMemory 并发数据竞争**（裸 ArrayList）+ 会话永不清理（GetHistory/ClearSession 是返回假成功的 stub）
- **IntentClassifier 纯数字误判**：输入 "600519" 被当画像引导回答，核心"输代码诊股"流程失效
- **PortfolioService 非线程安全** + `/api/portfolio/execute` 无确认/幂等
- **config.json 坏 JSON → 启动崩溃**（只 catch IOException，JsonUtils 抛 IAE）
- **API key 补全无条件覆盖更高优先级来源**（优先级反转，边界场景需确认）
- ProfileGuidanceAgent 会话无过期清理；UserProfileStore.load 对损坏 JSON 抛 NPE → 该用户永久 500
- ChatAgent.determineMarket 与 Market.detect 不一致（北交所/沪B 归为 US）
- 各 handler `Market.valueOf(...)` 非法值 → 500（应为 400）；limit 参数无上限

### 前端/CLI
- **契约错位批量失效（约 15 处）**：`fa diag` 名称/代码空白（后端返回 ticker/tickerName，CLI 按 code/name 解析）；`fa report` 空输出（后端只回 {html}）；`fa history`/`fa recent` 恒"无历史"（`extractArray` 对对象根恒空；前端 fetchDiagHistory 把整个对象塞 NDataTable → 诊股历史卡永不显示）；`fa kline` 美/港股 404（路由应为 `/us/kline/...`）+ `-b` 参数被忽略（硬编码 200）；`fa trend` 每次触发完整 LLM 诊断且字段不匹配；`fa batch --status` 缺 JSON body → 后端 NPE 500；`fa memory/stats/metrics/sector/collect/data/health-all/status -a/quote`（恒走 CN）键名或形态全部错位 → 输出空白/恒 0
- **前端回测整体失效**：`POST /api/backtest/run` 是异步 202 {runId}，HomeView/BacktestView 当同步结果用 → metrics/records 全空（CLI 的 SSE+轮询实现可复用）
- **ChatView 置信度 ×100 显示 8700%**（后端 confidence 已是 0-100）；**renderMarkdown 无转义直接 v-html → XSS**（DiagnosisPanel.formatDebateHtml 先转义是对的，可复用）
- **CLI 中危**：`-u/--url` 对 ApiClient 系命令无效（API_BASE 只读 env）；退出码恒 0；`fa scheduler` 遇 nextRun="none" 打印堆栈崩溃；`fa batch --score` 双重触发；503 静默失败；SSE readLine 阻塞可挂死
- **前端中危**：fetchQuotes/fetchKLine/selectStock 竞态（旧响应覆盖新数据）、ChatView SSE 无 onUnmounted 泄漏、diagnosis promise 可能永不 resolve、Settings 3 项设置 2 项不生效（AppHeader 硬编码 full/value）、fetchQuotes 无 r.ok 检查（空自选 → 400 → 垃圾行）、any 泛滥、StockInfo 接口未用

---

## 三、轻微问题（🟡）— 抽样列举

- **版本/仓库卫生**：根 pom parent 仍为 freeway-parent **1.3.7-SNAPSHOT** 而依赖已升 **1.3.8-SNAPSHOT**（本地 m2 已有 1.3.8）；`jujin-agent-cli/dependency-reduced-pom.xml` 被 git 跟踪（.gitignore 无效）；5 个 migration 工具（main 类）打进生产 jar
- **死代码/文档脱节**：`PipelineContract.validate()` 因 "hangs on debate:bear_2" 被 FIXME 禁用（该 hang 本身值得排查）；SearchRouter switch 全分支相同；per-role 记忆回顾恒空（reportsJson 只存 7 分析师）；DiagnosisCheckpoint save/load 无调用者；AnalystLockup prompt 字面 `%%`；`StrategyParams` 文档与 `9dc1324` 重构脱节；`StockMetaEntity` 未用；`DbKLineAdapter` 无参构造器（反射实例化即 NPE）；KLineVolumeFix 中 `<40` 与 `<50` 双重检查（前者死代码）
- **精度/格式**：`escapeJson` 不转义控制字符（JSONL 非法行被静默丢弃）；ConsensusCache 直拼 `Double.toString`（NaN/Infinity → 非法 JSON）；MetricsCollector `llmEstimatedCost` volatile double += 并发丢更新；KlineStore 单次 `ch.read/write` 未循环校验（本地文件通常全写）
- **边界判定**：北交所 430xxx/920xxx 被 TickerNormalizer/Exchange/Board 误判（sz/sh/SSE/MAIN）；`StockIdentity.equals` 含 name 与 javadoc 声称不符；`TopicNormalizer.empty()` 忽略参数；LocalDataStore searchCache key 含 '|' 时 TTL 错配；`ScoreUtils.scoreSentiment` 关键词子串误伤（"增长"命中"负增长"）
- **效率**：NewsCache/AnnouncementsCache.earliestDate 全量读文件；`DiagnosisStoreV2.lastHistoryEntryMatches` 每次 save O(n) 全读；MomentumStrategy 每候选重算 entryGate 反复全量解析基准文件；DataFeed.healthCheck 13 topic 逐个真实请求 600519；`fileLocks` 无界增长
- **其他**：`AgentApp` 启动打印硬编码 8080（忽略自定义端口）；`bin/agent.sh` health() 硬编码 8080；config.json 数字/数组值在 flatten 时静默丢弃；`AppModule` 每事件一个虚拟线程发 webhook 无节流；`FullHealth`/`/api/metrics` 无鉴权且响应含内部细节；日志注入（用户 message 原样拼 LOG）；`UserProfileStore.save` 从未被 PutProfile 调用（stub 端点）；ChatAgent 6 处 TODO（新闻/行情/自选/LLM 对话均"即将推出"）
- **CLI/前端轻微**：ANSI 无 Windows/管道检测、printWrapped 忽略 width、ApiClient 大量死代码与错误契约（indicator/portfolio 等）、1894 行单文件 Fa.java、HomeView/BacktestView 重复、CN 市值列 totalValue 与后端 marketCap 不一致、硬编码 start=2025-10-01、keep-alive 无激活刷新、DiagnosisPanel 进度分组与 formatDebateHtml 转义意识（亮点）

---

## 四、模块亮点（做得好的地方）

- **回测前视防护是显式设计**：T 日信号 → T+1 开盘成交、无开盘价不成交不回退收盘价、涨停按开盘价判定、费率/涨跌停/单位体系抽查全部正确、`WindowStats` 一次扫描 + 二分截断把 5534 股×500 日压成 O(1) 切片
- **KlineStore 并发写**：JVM 锁 + FileChannel 跨进程锁双保险、快路径 O(new) 追加、TreeMap 去重排序、并发测试覆盖——方向正确（缺陷仅在格式探测与读锁）
- **daily_chunk 按日打包**：6.87M 行 → 每交易日 BLOB，写入放大与读放大同时解决，magic+版本+CRC32 三重复核
- **HttpExecutor**：读超时补丁 + 按源令牌桶限流 + 指数退避 + 状态码重试集中配置，12 个 client 统一收口
- **SseBroadcaster**：每客户端串行队列 + 虚拟线程消费者 + 有界队列 + 毒丸，慢客户端不拖发布线程
- **降级设计**：分析师"暂不可用"不阻断 DAG；无 API key 时 LLM 依赖端点 503 + 帮助信息而非全挂；`parseJsonSafely` 两级容错；失败结果不写 AnalystCache
- **虚拟线程使用整体得当**：FlowDriver/预计算/回测/SSE 消费者均 VT；平台线程仅 acceptor 与调度器
- **momentum 重构落地质量高**：峰值回撤统一出场、21 日审视换股、减半仓防重复标记，实现与提交信息逐条对应；`RiskState` 会话隔离、实例级状态无静态串扰
- 评分缓存三级失效（权重哈希+数据版本+数据指纹）；配置级联有测试覆盖；全项目无硬编码密钥；API key 在 toString 中掩码

---

## 五、改进路线图

### P0（先做 — 正确性/资金/安全）
1. **堵回测前视**：A1 computeCtx 改用 `filtered` 且不回写 H2；A3 板块热度按 asOf 取快照；A4 DbKLineAdapter 4 参 fetch 回测模式返回空；A5 LLM 重放注入全局 as-of date + HOLD 不计赢 + 调用次数上限
2. **A2 停牌成交**：成交路径 openPrice 不回看，当日缺席 → 不成交并重排；补"停牌+挂单"回归用例
3. **B1/B2/B3 数据层三项**：KlineStore 格式探测排除 616 歧义（或加魔数/版本头）；读路径捕获 RuntimeException + 持锁；daily_chunk decode 改 `trim()` + 超长码拒绝 + 去重
4. **B4 + E1 + E2 安全三项**：userId 白名单 + 路径 containment；CORS 白名单收紧 + 写操作鉴权；错误响应去掉 `e.getMessage()`
5. **C1-C4 诊断正确性**：分析师无状态化（去掉实例字段）；PM 按请求风格解析仓位上限；fingerprint/缓存键加入 mode；解析失败重试且不写缓存

### P1（健壮性/成本/契约）
- 动量测试同步重构（A6）；D1 回填链修复；D2 DabanClient 竞态
- 统一 LLM 限流 + 429/5xx 退避 + backupUrl 故障转移；数值解析兜底；节点失败标记
- `/api/batch/run` 异步化 + cancel 生效；BacktestRun 并发上限 + 参数校验；compare 数量上限
- SSE：删除冗余心跳、断开中止诊断、单任务广播心跳
- 契约对齐：CLI 15 处 + 前端 12 处字段/形态错位；实现 ChatHandlers stub 或返回 501
- TopicCache isFresh 修复；PrecomputedFactorStore dbUrl 接 appDir；KlineStore 原子替换；JsonlCacheBase roll 失败不丢数据
- 注册 03:00 cleanup 任务；ChatMemory 加锁 + TTL；PortfolioService 加锁 + execute 幂等；config.json 容错启动

### P2（收尾）
- 死代码清理（PipelineContract hang 优先排查、SearchRouter、per-role 记忆、DiagnosisCheckpoint、migration 工具移出生产 jar）
- 假日表外置、因子精度（%.6f + 语义标度）、null vs 0、escapeJson 控制字符、北交所前缀、StockIdentity.equals
- 补测试：daily_chunk 短码/616B 边界、TopicCache 过期、回测模式泄漏、分析器并发串扰、LlmClient JSON 容错、LLM 回测成本上限
- 版本卫生：parent 1.3.8 对齐或注释说明；`git rm --cached dependency-reduced-pom.xml`；文档同步（strategy-design 出场规则、DATA_ARCH v0.0.13 版本戳）

---

## 六、统计概览

| 模块 | 🔴 | 🟠 | 🟡 | 最值得先修 |
|---|---|---|---|---|
| data-model/store | 3 | 11 | 20 | KlineStore 格式探测 + 读锁 |
| data-client/data | 5 | 20 | ~10 | 回填遮蔽 + DabanClient 竞态 |
| strategy/backtest | 4(+1 需确认) | 7 | 11 | computeCtx 前视 + 停牌成交 |
| analyst | 5 | 10 | 15 | 分析师单例串扰 + 缓存 mode |
| app | 3 | 14 | 12 | userId 路径遍历 + CORS |
| cli/前端 | 14 | 12 | 15 | 前后端契约对齐 |
| 合计（去重后约） | **~30** | **~60** | **~70** | |

> 说明：跨子代理报告有若干互相印证项（LLM_BACKUP_URL 死配置、SSE 心跳冗余、chat stub、PipelineContract hang、KlineStore 616 歧义、Market.valueOf 500 等），已在主代理交叉检查中逐一复核确认。

---

## 修复状态追踪（2026-08）

### 第一批（P0 已完成 ✅）
| 编号 | 问题 | 修复 |
|---|---|---|
| B4 | userId 路径遍历 | `UserProfileStore` 白名单+containment，5 个 handler 400 校验 |
| E1 | CORS `*` | `AgentApp` 默认收紧为 localhost:3000 源 |
| E2 | 错误消息泄漏 | 全局/批量/聊天三处改固定文案+日志 |
| B1 | KlineStore 616 歧义 | 内容级判别（44/56 间距日期校验），无法判定拒写 |
| B2 | 读路径崩溃 | catch RuntimeException + readFully/writeFully 循环读写 |
| B3 | daily_chunk code 契约 | 空格补齐+拒超长+TreeMap 去重；decode trim() |
| A1 | computeCtx 前视 | 改用 filtered（≤date）窗口计算 |
| A2 | 停牌陈旧价成交 | openPrice 去掉回看，缺席→不成交重排 |
| A4 | DbKLineAdapter 回测泄漏 | 4 参 fetch asOf 非空返回空 |
| C1 | 分析师单例串扰 | currentSession/Store/Style 改 ThreadLocal 会话上下文 |
| C2 | PM 仓位上限脱节 | 从 ctx 解析生效风格 + 数值解析兜底 |
| C3 | light/full 缓存冲突 | mode 入指纹与 NodeDetailCache 文件名 |
| C5 | 坏输出污染缓存 | 空 JSON/空摘要按失败处理，不写缓存 |

### 第二批（已完成 ✅）
| 编号 | 问题 | 修复 |
|---|---|---|
| A3 | 板块热度前视 | `SectorHeatService` 新增 asOf 历史快照（按行日期索引二分/尾扫+有界缓存）；FactorEngine 与市场上下文按日取 |
| A5 | LLM 重放前视 | 全局 as-of 注入：Fundamentals 财报、Catalyst 日期水印、SearchRouter 新鲜度+未来过滤、搜索缓存键、ResultAssembler 日期；HOLD 只在上涨计赢；重放 30 交易日成本上限 |
| D1 | 回填被缓存遮蔽 + 刷新旧数据 | `DataFeed.fetch` 加适配器排除集，回填排除 db-kline；`fetchAndStoreKLine` 补 US/HK/周月线派生路径，getKLine 无条件重查 |
| D2 | DabanClient 竞态 | 每日期 in-flight future（并发共享请求）+ 10 分钟失败冷却 |
| A6 | 动量测试红灯 | 6 个测试同步重构行为（减半仓/统一峰值回撤出场/阶梯 2 档/排名不再出场）；顺带修复 `PortfolioConstruction` 峰值下限 bug（merge 存负值致亏损仓永不止损） |
| D3 | 契约错位高价值项 | 前端回测改"202→轮询→取结果"异步（两视图）；诊股历史取 history 数组；CLI parseDiagResult 兼容 record/map 双形态；`fa kline` US/HK 路由修正 + `-b` 生效 |

### 验证
- `mvn -o compile` / `test-compile` 全绿
- 测试：store 17/17、backtest 115/115（修复前动量测试 6 红灯）、MomentumStrategyTest 14/14
- 前端：vue-tsc 错误 17（基线 19，未新增）；vite build 通过
- 未改动的已知问题：A5 剩余（重放结果不落库、search 源路由死代码）、P1/P2 清单见上文

### 第三批（已完成 ✅）
| 编号 | 问题 | 修复 |
|---|---|---|
| 🟠-6/7 | LLM_BACKUP_URL 死配置 + 无并发节流 | `LlmClientDefault`：主网关失败自动故障转移备份网关；全局信号量并发上限（`LLM_MAX_CONCURRENCY`，默认 8） |
| app #5 | BacktestRun 无并发上限 + 参数不校验 | 信号量并发上限 3（回测完成才释放）；capital 有限值域、日期格式/先后校验 → 400 |
| app #6 | Compare/BatchDiagnose 无数量上限 | codes ≤10（Compare）/自选 ≤10（BatchDiagnose），超限 400 |
| app #12 | config.json 坏 JSON 启动崩溃 | `AgentConfigLoader`/`ConfigBootstrap` catch RuntimeException 降级 + 1MB 大小上限 |
| app #13 | API key 补全覆盖高优先级 | 高优先级（application.*/CLI）已提供时不再覆盖（putIfAbsent 语义） |
| app #9 | ChatMemory 竞争 + 无 TTL + stub | CopyOnWriteArrayList 并发安全 + 24h 闲置 TTL 惰性清理；`/api/chat/history` 返回真实会话与消息、`DELETE /api/chat/session` 真实清空（支持按 userId） |
| app #10 | IntentClassifier 纯数字误判 | 5-6 位纯数字（股票代码）不再判画像引导；引导回答限 1-4 位 |
| app #11 | PortfolioService 非线程安全 | execute/state 加 synchronized |
| app #16 | cleanup 任务未注册 | 注册每日 03:00 cleanup：checkpoint 1 天 / batch 输出、回测快照、节点缓存 14 天 |
| app #7/#8 | SSE 心跳冗余 + O(N²) | 移除每连接心跳广播（框架 SseEmitter 自带 15s `: ping`）；流式诊断移除自建心跳 executor（消除异常路径泄漏）；连接线程轻量自检 |
| store #8 | JsonlCacheBase roll 失败丢数据 | roll 失败仅告警仍追加；无界队列改有界（10K）+ CallerRunsPolicy 背压 |
| D3 剩余 | CLI 契约 | extractArray 容忍空白 + 任意根形态；`fa scheduler` nextRun 短串不崩溃；`fa batch --status` 对齐新批量系统 GET /api/batch/status；后端 BatchDiagnosisStatus 缺 codes → 400（不 NPE） |

### 验证（第三批）
- `mvn -o compile` / `test-compile` 全绿
- 测试：store/backtest/model 全绿（backtest 115/115）
- 未做（后续候选）：TopicCache isFresh 语义确认（标"需确认"）、PrecomputedFactorStore dbUrl 接 appDir、KlineStore 原子替换、LLM 429 退避细化、前端 17 个既有 TS 错误

### 第四批（P2 已完成 ✅）
| 编号 | 问题 | 修复 |
|---|---|---|
| store #4 | TopicCache isFresh 恒真 | 新闻/资金流/基本面三个 TopicCache 的 DataItem 时间戳改为**数据自身最新日期**（≤asOf），新鲜度档位（NEWS 7d/FUNDAMENTAL 30d）恢复生效；新增 FundFlowCache.latestDate、FinDataStore.latestDate |
| store #6 | PrecomputedFactorStore dbUrl 双硬编码 | 构造器注入 `@Inject("appDir")`，`jdbcUrl(Path)` 静态派生；AppModule 注册同步同源（消除改一处漏一处） |
| store #7 | KlineStore 慢路径崩溃窗口 | writeAll 补 `force(true)`（fsync）；注释说明为何不用 tmp+rename（跨进程 FileChannel 锁按 inode，rename 会失效锁协议） |
| store #13 | 因子 %.2f 截断 | `serializeFactorMap` 改 %.6f（小量级因子不再落 0） |
| 🟡 | escapeJson 漏控制字符 | 补 \b/\f/\u0000-\u001F 转义（JSONL 行不再被静默丢弃） |
| 🟡-22 | AnalystLockup prompt 字面 `%%` | 改 `%`（无 formatted 的纯文本块） |
| 🟡 | 死代码 | 删 StockMetaEntity、DbKLineAdapter 无参构造器、KLineVolumeFix 死检查；`git rm --cached dependency-reduced-pom.xml` |
| 🟡-10 | TradingCalendar 假日表 | US 改为**规则生成 2024-2030**（MLK/总统日/Good Friday/阵亡将士/劳动节/感恩节/Juneteenth + 周六→周五、周日→周一顺延，复活节算法）；CN 扩展 2028-2029 大节 |
| 🟡-4 | 北交所前缀误判 | marketPrefix/Exchange/Board：43x/83x/87x/88x 与 920xxx 归 BSE/bj（原误判 sz/sh/SSE） |
| 🟡 | 日志注入 | ChatAgent 用户消息拼日志前去换行（防伪造日志行） |
| 🟡 | 端口硬编码 | AgentApp 启动打印读实际配置端口；bin/agent.sh health() 读 agent.port 文件 |
| D3 剩余 | CLI 契约 | `fa quote` 美/港路由修正（/us|hk/quote/...）；`fa memory list` 解析 {count,entries} + ticker 字段 |
| 前端 | 17 个 TS 错误 | 全部清零：BacktestView/BatchView 结果类型化、catch unknown 修复、AppHeader 未用导入清理；vite build 通过 |

### 验证（第四批）
- `mvn -o compile` / `test-compile` 全绿；全量测试 253/253 通过（BUILD SUCCESS，排除外部不可达的 MootdxClientTest）
- 前端 vue-tsc 0 错误（基线 19）、vite build 通过
- 未做（标注需人工确认或低优先）：TopicCache isFresh 修复后的行为观察、CN 端午/中秋 2028-2029 农历日期、migration 工具移出生产 jar（无自动触发风险）、CLI 其余 ~8 处展示层契约（trend/collect/stats/sector/metrics）

### 第五批（清理收尾 ✅）
| 项目 | 处理 |
|---|---|
| CN 2028-2029 端午/中秋 | 用农历天文历法库精确换算：2028 端午 5/28、中秋 10/3（与国庆重叠已去重）；2029 端午 6/16、中秋 9/22；仅列法定当日（调休以官方公布为准） |
| migration 工具出生产 jar | 5 个 main 类工具（FactorIcAudit/IndexKlineReimport/IndexUniverseCleanup/KLineVolumeFix/MarketDailyMigrator）git mv 到 src/test —— 可编译可用、不进生产 jar |
| CLI 剩余契约（8 处） | `fa trend`（code/decision/trend/hasPrevious）、`fa stats`（memoryEntries/markets）、`fa metrics`（diagnosis.total/llm.tokensUsed）、`fa data stats`（code/bars/storePath）、`fa data freshness`（fresh/latestKLine/today）、`fa collect --freshness`（同上）、`fa sector trend`（hottest 数组）、`fa sector acc`（entries 数组 name/heat/delta/trend/avgChange/consecutiveDays）、`fa health-all`（扁平 server/kline_store/news_cn 键） |

### 验证（第五批）
- `mvn -o compile` / `test-compile` 全绿；全量测试 253/253 BUILD SUCCESS（排除外部不可达的 MootdxClientTest）
- 过程中修复：2028-10-03 国庆/中秋重叠导致的 Set.of 重复元素错误（测试捕获，9 个 TradingCalendarTest 恢复全绿）
- 前端 vue-tsc 0 错误（上批）、vite build 通过

### 全部五批累计：**58 项修复**，`audit-report.md` 修复状态表为最终权威记录。

### 代码打磨（全量 review 后）
| 打磨点 | 处理 |
|---|---|
| PmDecider 数值收敛 | 冗余条件判断简化（confidence/pos 统一 `Math.max(0, Math.min(...))`） |
| ChatMemory 清理节流 | sweepStale 加 60s 节流（高频聊天不再每次全表扫描）；常量顺序整理 |
| SectorHeatService 缓存清理 bug | `pruneAsOfCaches` 原只清 cutoff 当天前缀 → 修复为清所有早于 cutoff 的日期（旧日期因子无限累积） |
| SectorHeatService 重复代码 | getHeatMap/getHeatMapAsOf 合并为 buildHeatMap 共用序列化 |
| "db-kline" 魔法字符串 | `DbKLineAdapter.NAME` 常量 + DataBackfillService 三处引用 |
| AnalysisModule.purgeOlderThan 死参数 | tag 参数接入日志 |
| 前端轮询冗余 | 删多余 break；两视图 catch 统一 `(e as Error).message ?? String(e)` |
| **框架 SNAPSHOT 适配（编译断链）** | 本地 m2 的 freeway-flow 今日更新（MarkerIndex → FlowMarkerIndex，移除 knownMarkers()）导致 GraphSetup 编译失败 → 自持 registeredMarkers 集合完成注册校验 |
| migration 空目录 | 移除 |

### 打磨后验证
- `mvn -o compile` / `test-compile` 全绿；全量测试 253/253 BUILD SUCCESS（排除外部不可达的 MootdxClientTest）
- 前端 vue-tsc 0 错误；vite build 通过

### FIXME 根因调查：PipelineContract.validate() "挂起"（已修复 ✅）
- **现象**：`GraphSetup.ensureReady()` 中 `PipelineContract.validate()` 被 FIXME 禁用（"hangs on debate:bear_2"）
- **调查方法**：新增 `PipelineContractHangReproTest` 独立线程 + 10s 超时复现 → 确定性复现 → 捕获线程异常
- **真相**：**不是挂起，是抛异常**——`nodeContract("debate:bear_2")` 的 `Set.of(...)` 中 `KEY.debate_summary("bear",2)` 与 `KEY.summary("bear_2")` 生成**同一 key**（`"bear_2_summary"`），`Set.of` 对重复元素抛 `IllegalArgumentException: duplicate element: bear_2_summary` → 校验线程异常死亡 → `ensureReady` 的 synchronized 块中 `engineReady` 恒 false → 调用方重试死循环，表象为"挂起"
- **为什么只点 debate 不点 risk**：debate 的 side 短名（bull/bear）与 dm 前缀一致 → key 冲突；risk 的 stance 全名（aggressive）与 rm 短名（agg）不同 → 不冲突
- **框架侧的角色**：`engine.markerIndex().knownMarkers()`（旧 freeway FlowMarkerIndex，今天已随 a0eb318 移除）只负责提供 marker 集合，**挂起与框架无关**——是 jujin-agent 自身 `Set.of` 用错
- **修复**：debate/risk 节点的 produces 改为显式 add 去重（同一 key 声明两次语义不变）；恢复 `GraphSetup` 中被禁用的 `PipelineContract.validate(registeredMarkers)`（自持集合替代已移除的 knownMarkers）
- **验证**：repro 测试 10s+ 挂起 → 0.081s 完成；全量 254/254 BUILD SUCCESS

---

## 重构后复核审计（2026-08-18，55 提交重构之后）

### 一、修复保留核对：58 项全部保留 ✅

| 域 | 核对项 | 结果 |
|---|---|---|
| 数据域 | 15 项（KlineStore 616/读锁、daily_chunk、DbKLineAdapter、回填排除集、DabanClient、TopicCache、因子精度、escapeJson、北交所、TradingCalendar、JsonlCacheBase、HttpExecutor…） | 14 ✅ 逐字节/语义保留；1 ⚠️ 结构性变更（PrecomputedFactorStore jdbcUrl → @Inject Database，三库→两库合并，功能等价） |
| quant 域 | 6 项（computeCtx 前视、停牌成交、回测泄漏、动量测试 14/14、峰值下限、asOf 消费） | 6 ✅ 保留；**策略实现类重构零改动**（最强等价性证据），106/106 测试绿 |
| app/web 域 | 12 项（userId/CORS/错误泄漏/BacktestRun 上限/Compare 上限/ChatMemory/IntentClassifier/PortfolioService/cleanup/SSE/config.json） | 12 ✅ 保留 |
| analyst/CLI/前端 | 10 项（ThreadLocal 串扰、PM 风格、mode 隔离、坏输出、重放 as-of、LLM failover、PipelineContract 修复、CLI 契约、前端 TS） | 10 ✅ 保留，vue-tsc 实测 0 错误 |

### 二、重构引入的新问题（🔴 2 / 🟠 9 / 🟡 29）

#### 🔴 严重
| # | 问题 | 位置 |
|---|---|---|
| R1 | **LlmGate 白名单过度匹配**：无 LLM 部署下 `/api/analysis/history|stats|latest`、`/api/backtest/progress|results|latest`、`POST /api/analysis/batch/status` 等**常驻纯读端点**被 `{code}` 参数模式误打 503（`POST /api/backtest/run` 能跑但轮询 progress 全挂） | `web/LlmGate.java:32,41,45` |
| R2 | **KlineStore.sanitize 成交量闸门误伤 US/HK**：`volume ≥ 1e8` 无条件丢弃（按 CN 手数设计），美股 NVDA 等日成交常超 1 亿股 → 美股 K 线静默缺 bar，诊断/回测均线动量失真 | `data/db/KlineStore.java:412-415` |

#### 🟠 中等
| # | 问题 | 位置 |
|---|---|---|
| R3 | **回测缓存缺失路径仍 live fetch**（"防泄漏"只修一半）：`TopicCache.isFresh` 的 asOf 守卫只覆盖缓存有数据；缓存为空时 19 个适配器仅 DbKLineAdapter 有 4 参 asOf 防护，其余 18 个返回今日实时数据混入历史重放 | `data/store/LocalDataStore.java:216-227` |
| R4 | **value 逆向模式依赖未规范化参数**：`"value".equals(strategyId)` 对 `VALUE`/`valuecontrarian` 请求静默丢失逆向加仓倍率（回测结果随请求拼写变化） | `AnalysisBatchHandlers.java:431` |
| R5 | **FactorEngine.cacheOnly 全局标志竞争**：并发回测补算时 A 的 finally 复位会切掉 B 的缓存模式 → B 可能触发网络调用，破坏"回测零网络"契约 | `FactorEngine.java:77-86` |
| R6 | **PipelineContract produced() 角色名漂移**：`"analyst:"+role()`（role_market）vs consumed()/GraphSetup 短名（market）→ 分析师产出校验整体失效 + 每次启动 ~20 条 WARN 噪音（与已修挂起同源的残留形态） | `PipelineContract.java:68,77` |
| R7 | **`fa backtest --strategy` 缺省必 400**：CLI 不传 `-f` 时不拼 start，后端强制要求 → 文档最常用命令形式必然失败 | `Fa.java:671-674` |
| R8 | **AnalystBase 输出字段仍是实例字段**：SESSION_CTX 只隔离输入侧，mySummary 等 volatile 字段在 set 与 NodeOutput.put 读回间存在跨诊断脏写窗口（低概率跨股结果污染） | `AnalystBase.java:34-36,145-167` |
| R9 | **迁移/审计工具指向已合并的 precomputed 库**：三库→两库后 3 个工具硬编码旧路径，旧文件已删则失败、保留则操作过期数据 | `app/src/test/migration/*` |
| R10 | **MarketHandlers.error 吞异常不记日志** + 批量端点逐行泄漏 `e.getMessage()` 到响应 | `web/handler/MarketHandlers.java` |

#### 🟡 代表项（29 项中挑关键）
- CLI 契约 10 处：`fa backtest --list` 键错位（strategyId vs strategy）、`fa memory show` code vs ticker、`fa overview` decision vs lastDecision、`fa status -a` checks 结构、`fa datafeed` lastItemCount 不存在、`fa dag` 期望 JSON 实为 PlantUML、`fa report` 期望诊断实为 {html}、`fa portfolio execute` 字段、`fa kline` HK 忽略 -b、`--timing5/3/1` 静默忽略
- ChatAgent 诊股 streamUrl 硬编码 CN 路径 + momentum 风格（美/港股聊天诊股走错 handler）
- 注释漂移 6 处（precomputed 独立库/物理隔离等过时注释）、合并残留 FQN 引用、LimitUpCache escapeJson 弱实现、MarketDailyStore IoC 死参数、测试缺口（616 歧义/2028 农历/asOf 分支无用例）

### 三、总评
- **重构质量高**：58 项修复全部保留；策略实现零改动（Plugin 化是薄包装）；multi 移除干净无残留；路由唯一注册点无冲突；vue-tsc 0 错误；全量 244/244 测试 BUILD SUCCESS
- **问题集中在三类**：① 重构新增代码的越界（LlmGate 白名单、sanitize 闸门）；② "宣称已修但未修全"（回测泄漏缓存缺失路径）；③ 契约层字段名漂移（produced 角色名、CLI 读键 vs 后端写键）
- 建议修复顺序：R1 → R2 → R3 → R4/R6/R7 → R8/R9/R10

### 重构后复核修复（R1-R10，已完成 ✅）
| # | 问题 | 修复 |
|---|---|---|
| R1 | LlmGate 白名单过度匹配（🔴） | `LlmGate` 新增 `LLM_FREE_PATHS` 静态放行集（history/stats/latest/progress/results/batch-status），优先于参数模板 |
| R2 | KlineStore.sanitize 误伤 US/HK（🔴） | 成交量阈值按 market：CN 1e8 手 / US-HK 1e10 股（sanitize 传入 market） |
| R3 | 回测缓存缺失路径仍 live fetch | `LocalDataStore.query` step 3 加 `session.asOfDate() == null` 守卫（回测缺失即返回缓存/空，不 live fetch） |
| R4 | value contrarian 别名 bug | `"value".equals(plugin.id())`（规范化 id 替代原始请求串） |
| R5 | FactorEngine.cacheOnly 并发竞争 | 全局 volatile → **ThreadLocal**（并发回测补算互不干扰，"回测零网络"契约恢复） |
| R6 | PipelineContract produced() 角色名漂移 | produced 的 key 改短名（role_ 前缀剥离）+ `"fundamentals".equals(shortName)` 判断修复（STRUCTURED_FINANCIALS 从未入表的隐藏 bug 一并修复） |
| R7 | fa backtest 缺省 400 | CLI 缺省 `start=今天-3年`（与 pc-* help 一致） |
| R8 | AnalystBase 输出字段并发脏写 | mySummary/mySentiment/myConfidence 实例字段 → **ThreadLocal OutputState**（与 SESSION_CTX 对称，彻底无实例可变状态） |
| R9 | 迁移工具指向已合并库 | FactorIcAudit/IndexUniverseCleanup/MarketDailyMigrator 改指 `StoragePaths.STORE_FUNDAMENTALS`；MergePrecomputedIntoMain 标注一次性 |
| R10 | 错误处理统一 + ChatAgent 路由 | MarketHandlers.error 补 LOG；4 个批量端点逐行 error 收敛为固定文案 + LOG.warn；ChatAgent 诊股 streamUrl 按市场拼 /us\|hk/analysis 路由 |

### 验证（R1-R10）
- `mvn -o compile` / `test-compile` 全绿；全量 244/244 BUILD SUCCESS
- 前端未改动（vue-tsc 0 错误保持）

### 🟡 清理批次（重构后复核剩余项，已完成 ✅）
**CLI 契约 10 处**：`--list` 键对齐（strategy/start/end/trades）、`memory show` ticker、`overview` lastDecision、`status -a` extractFields 支持字符串值、`datafeed` 主视图 markets + detail 改迭代 map、`dag` 直接打印 PlantUML、`portfolio execute` 显示 trade/cash、HK kline 后端支持 bars 参数（映射 Yahoo range 档位）、`--timing*` 标注预留、extractFields 正则增强

**注释/死代码**：PrecomputedFactorStore/MarketDailyStore/AgentApp/KlineMarketDataAccess 过时注释 4 处同步两库合并；DataBackfillService/DataServiceImpl 合并残留 FQN → import；LimitUpCache 弱 escapeJson → DataUtils.escapeJson；MarketDailyStore IoC 死参数删除；GateContext.EMPTY 未用删除；MomentumStrategy 类注释更新（减半仓/峰值回撤/21日审视）+ 悬空 javadoc 清理

**前端/Chat**：ChatView sessionId 持久化（修复只读不写 → 会话恒 default）；/health/all 的 news_cn 探测改本地 NewsCache（不再每次健康检查真实抓东财）；AnalystCache 注释与实现对齐

**测试缺口**：KlineStoreTest +2（616B 歧义内容判别、US 高成交量 sanitize）；TradingCalendarTest +2（2028/2029 端午中秋、US 感恩节/劳动节/周六顺延）

### 清理批次验证
- `mvn -o compile` / `test-compile` 全绿；全量 248/248 BUILD SUCCESS（新增 4 个回归测试）
- 前端 vue-tsc 0 错误

### 重构后复核总账
- 58 项修复核对：全部保留
- 新问题：🔴2 + 🟠9 已全部修复（R1-R10）；🟡29 已清理 ~20 项
- 剩余低优先：两套择时上下文实现统一（预存在，需业务决策）、cashBufferPct 语义决策、ScoreSlot/RecommendationService 策略扩展、ChatView DIAGNOSIS 分支（防御性保留）、CLI report 端点（{html} 展示改造）

### #6-#16 清理批次（已完成 ✅）
| # | 问题 | 修复 |
|---|---|---|
| #6 | 未知策略 500 | 改抛 `ApiSupport.badRequest` → 400（含可用策略列表） |
| #7 | Search limit 非数字 → 500 | `ApiSupport.intParam` 容错回默认 10 |
| #8 | ProfileHandlers body 空 → NPE | 4 个端点统一判空 → 400 |
| #9 | GET batch/status 落入 {market} 路由 → 500 | BatchDiagnose market 枚举校验 → 400 |
| #10 | 引导会话只增不减 | ConversationSession 加 lastActiveAt/touch + 24h TTL 60s 节流惰性清理 |
| #11 | fullCheck 名不副实 | javadoc 明确"当前等价 quickCheck，可覆写扩展" |
| #12 | REL_MOMENTUM 权重 0 注释矛盾 | 注释修正（对照实验暂不启用） |
| #13 | StrategyParams 重复区块注释 | 删除重复块 |
| #14 | TopicCache asOf 分支无测试 | 新增 `TopicCacheAsOfTest`（3 用例：回测恒新鲜/实时陈旧刷新/空缓存） |
| #15 | fa report 恒空 | 改读 {html} 落盘到 ~/.jujin-agent/outputs/reports/ |
| #16 | MootdxClientTest 外部不可达致 ERROR | @Disabled 标注（网络恢复移除注解即可回归，不再需 -Dtest 排除） |

### 验证
- 全量 252/252 + 1 Skipped（Mootdx @Disabled）BUILD SUCCESS，`mvn test` 无需排除参数

### 待拍板项实施（方案 A，已完成 ✅）
**任务 1：两套择时上下文统一**
- `KlineMarketDataAccess.computeCtx` 完全对齐 `FactorPrecomputeService.computeMarketContext`：改用 `TimingScoreUtil.score`（四维度完整公式）+ `TimingScoreUtil.regime`（≥200 根才算）+ drawdown/benchChange 同口径
- 修复的隐性不一致：原 computeCtx 用简化 MA 交叉公式、regime 恒 1、benchChange 用 **20 日涨幅**（预计算用 **1 日涨幅**）→ 预计算范围外日期（实时补算路径）择时分/regime/涨幅与范围内跳变

**任务 2：cashBufferPct 落实语义（方案 A）**
- `PortfolioManagerImpl.apply` 入场资金池：`pool = min(availableCash × (1 − cashBufferPct), singleMaxPct × nav × enterCount)`——value 15% / garp 5% / aigu 5% 缓冲真实生效（momentum 0% 不受影响）
- 注意：回测基线将变化（资金利用率下降），需重新校准预期

**任务 3：market_context 单写方（方案 A）**
- market 快照库为唯一写入方：预计算批量写与回测补算单日写均只落 market 库
- 主库不再建表/写入：删 PrecomputedFactorStore 的 DDL_MARKET + MERGE_MARKET + upsertMarketContext/Batch；FactorPrecomputeService/KlineMarketDataAccess 的 else 写入回退分支改告警/删除
- `getMarketContext` 读取回退保留（旧库文件仍可读旧数据，新库无表返回 empty 无害）

**任务 4：主库 URL 统一派生**
- AgentApp `freeway.db.url` 改用 `StoragePaths.ROOT.resolve(StoragePaths.STORE_FUNDAMENTALS)`（原硬编码 user.home 拼接）
- AppModule market 库注册改用 `StoragePaths.ROOT`（原 `Path.of(user.home, ...)`）

### 验证
- 全量 252/252 + 1 Skipped BUILD SUCCESS（cashBufferPct 落实未破坏 PortfolioManagerTest/ValueStrategyTest）
- 四任务全部编译验证通过
