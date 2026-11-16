# jujin-agent 演进路线

> last updated: 2026-11-16 | v0.1.12

---

## 已完成

### 核心管线
- 39 节点 DAG（两档暴露：light 21 / full 39；medium 32 保留在图定义中）
- 三市场诊断 (CN/US/HK)
- 7 分析师并行 + Quality Gate + Manager + AssumptionExtractor + 多轮辩论 + NeutralDebate + Observer + CatalystHunter + Plan + Trader + 三方风险 + CompletenessGate + PM
- 5 档决策 (BUY/OVERWEIGHT/HOLD/UNDERWEIGHT/SELL) + 仓位
- 4 投资风格（价值逆向 / 趋势动量 / 成长GARP / 量化对冲）

### 数据供给架构 (v0.0.7 — 推送→拉取)
- `DataSpec` — 分析师声明数据需求（topic + 新鲜度 + 最小条数）
- `DataSession` — 诊断级隔离，同诊断内相同 topic 只需首次拉取
- `TopicDataResolver` — cache-or-fetch 本地优先数据层，封装 KlineStore/NewsCache/FundamentalsCache/FundFlowCache + DataFeed
- 6 分析师 + CatalystHunter 迁移到 `store.query()` 拉取模式（MarketAnalyst 直接使用预计算 TechnicalSummary，不走 DataFeed）
- 移除 `fetchAllTopics()` / `topicCache` 旧推送式管线
- `DataItem.stockCode` — 跨股数据身份标识 + `AnalystBase.filterByCode()` 防御过滤
- 风格感知搜索缓存（momentum 10min / quant 8min / garp 20min / value 30min）
- `DataCollector` 三层采集体系（watchlist + 全市场，全量 + 陈旧增量），200ms 限流，ST 自动过滤
- 多周期 K 线（WEEKLY_KLINE / MONTHLY_KLINE DataTopic + KlineStore Period 后缀 + MarketAnalyst 周线共振）

### 可靠性
- Token 感知 (TokenCounter — 被动日志监控，主动截断待实现)
- 分析师失败重试（AnalystFundamentals 3 attempts；其余 6 分析师 2 attempts）
- 多模型 fallback 基础设施就绪（LLM_BACKUP_URL + backupUrl 字段），调用路径未接入
- HK/US K-line 失败降级（不阻断 DAG）
- Phase B 反思 (DiagnosisMemory + 自我评估连续性)
- 分析师低数据 graceful degradation（无数据也产出报告，不阻断 DAG）

### 数据源覆盖
```
A股: 行情 + K线(KlineStore) + 新闻 + 情绪(股吧) + 资金流 + 龙虎榜 + 一致预期 + 概念 + 行业 + 三表 (11源)
美股: 行情 + K线(Sina) + 新闻(EastMoney) + 三表 (4源)  
港股: 行情 + 新闻(EastMoney) + 三表 (3源)
```

### 架构与数据层（2026-08 清理收敛）
- 独立 `jujin-gateway` 服务、GitHub/本地仓库、BFF gateway-token 端点和 Agent
  gateway token 通道已删除；provider key/LLM 调用/计价/账单统一在 Agent
- 模块重构 9→5：数据域四合一、回测域合并（strategy+backtest→quant，包名统一 `com.jujin.agent.quant[.backtest]`）
- 统一 HTTP 层：`web/HttpModule` 唯一路由注册点 + LlmGate 单源门控 + ApiException 统一错误
- H2 三库→两库合并（业务库 + 回测快照库），连接池配置化，URL 参数对齐

### 代码质量
- 投资风格 `PhilosophyProfile` → `InvestStyleProfile` 全链路标准化
- `KEY` 常量全量读写审计 + 死代码清理（`DATA_ITEMS`、`COMPLETENESS_PCT` 已清；6 个 PLAN/TRADER 子 key 残留待清理）
- `topicCache` 推送式管线已完全移除
- Edge 浏览器缓存污染排查（确认无 service worker 相关风险）
- `KLineChart` 空数据 guards

---

## 后续方向

### Scheduler 架构评估：内嵌选主 vs 独立服务（2026-11-16）

> 结论：暂不把 scheduler 拆成独立网络服务；推荐 **Agent 内嵌 + PostgreSQL 租约选主 +
> 任务级 run 锁**。当前 `AGENT_SCHEDULER_INFRASTRUCTURE_ENABLED` 是短期手动开关。
> 详细调研与方案见 [`docs/scheduler-architecture-evaluation.md`](docs/scheduler-architecture-evaluation.md)。

### P2 机制评估：能力手册 / 只读 research / 消息 rewind（2026-11-16）

> 状态：**方案评估完成，未实现**。详细设计、边界与验收见
> [`docs/p2-evaluation.md`](docs/p2-evaluation.md)。

| 项 | 成本 | 建议 | 触发条件 |
|---|---|---|---|
| P2c 消息级 rewind | M | **优先**：事件溯源逻辑截断，不物理删除、不自动重跑；副作用不撤销 | 产品确认“回到某轮重问”的需求与副作用文案 |
| P2a `ability_manual` | S | 条件性：先量化工具选择错误；只加一个常驻只读手册工具，先写手册内容 | 工具选择/参数错误有数据，或工具数约 50+ |
| P2b 只读 research subagent | L | 暂缓：异步、单层、只读、有界结果；账单带 parent/task 归属 | 出现真实多标的研究/报告复核需求 |

推荐顺序：**P2c → P2a → P2b**。P2 不打包成一个版本；不做可写 fork、子代理嵌套，
也不自动重跑 rewind 前的 prompt。当前基线：2095 tests / 0 failed。

### 会话机制吸收计划

Cindy 的对话状态机、上下文重建、输入接纳与异步问题实施计划见
[`docs/cindy-conversation-adoption-plan.md`](docs/cindy-conversation-adoption-plan.md)。P0 先固定工具可见面，P1 再做上下文重建与输入投递。

### 计费与运营可靠性（2026-11-15）

| # | 事项 | 当前状态 | 下一步 |
|---|---|---|---|
| A1 | **BFF 账单对账超时告警** | 已把超时记录为 `bff_bill_pending.status=TIMEOUT`、`alerted_at`，并打 `LOG.error`；**未接入外部告警系统** | 增加 `AlertPort` + Webhook 适配（企业微信/钉钉/飞书/自定义 HTTP）；推送 `turnId/accountId/等待分钟/lastError`；同一 `turnId` 只告警一次；失败重试并记录投递状态 |
| A2 | 告警凭据与配置 | 当前无 | `BFF_ALERT_WEBHOOK_URL` / `BFF_ALERT_WEBHOOK_SECRET`（或复用部署 Secret），缺失时只保留 ERROR 日志，不阻塞 BFF |
| A3 | 告警验收 | 当前由 `BffChatProxyTest` 覆盖 TIMEOUT 状态与 `alerted_at` | 增加 Webhook 桩测试：超时触发一次、重复扫描不重复推送、Webhook 失败可重试、日志/DB 与推送内容一致 |

> 备注：A1 只做“告警外发”，不改变账单补扣与幂等入账语义；账单仍由
> `bff_bill_pending` + Agent `turn_bill` 对账，不能因为告警失败而静默丢账。

### 高 ROI（推荐优先）

| # | 功能 | 说明 | 工作量 |
|---|---|---|---|
| 1 | **数据源替代** | 股吧/Guba 端点废弃 → 寻找替代 API 或降级策略（雪球公开 API 已永久关闭，相关 adapter 已移除） | 中 |
| 2 | **历史全量 JSON 导出** | `/api/diagnosis/history/export` 导出完整诊断历史为结构化 JSON（含 reasoning/reports/plans） | 极小 |

### 低 ROI（暂缓）

| # | 功能 | 原因 |
|---|---|---|
| 6 | Docker 化 | 本地开发场景不需要 |
| 7 | Email 通知 | 需要外部 SMTP 服务配置 |
| 8 | WebSocket 实时推送 | 已用 SSE events 替代，功能等价 |
| 9 | 美股 SEC EDGAR | 需额外数据源适配，用户群体小 |
| 10 | DeepeningAnalyst 多轮挖掘 | 分析师目前单轮效果已够，`DataSession.extend()` 接口已预留 |

---

## 版本历史

| 版本 | 核心 |
|---|---|
| v0.0.1 | 24节点DAG + 三市场 + 回测 + 对比 + 持仓 + 定时 + 信号数据 |
| v0.0.2 | Fallback + 风险指标 + 股吧 + HTML报告 + 价格预警 |
| v0.0.3 | 三档深度 + 批量诊股 + 财务报表 + 行业数据 + 诊断历史H2 + 数据层重构(DataSource/Adapter) |
| v0.0.5 | 投资风格 + 推送→拉取数据架构 + DataItem.stockCode 跨股防御 + 风格感知搜索缓存 |
| v0.0.6 | 规范审计 + bug修复 + IoC收敛 + KEY审计 + 7文档对齐 |
| v0.0.7 | 月线多周期 + DeepSeek合规 + Plan结构化 + Manager深化 + 分析师置信度 + 诊股缓存 |
| v0.0.12 | 全市场采集 + 200ms限流 + ST过滤 + 回测独立日志 + 六层目录重构 + 因子前瞻审计 |
| v0.0.13 | 预计算多库（market.daily_chunk）+ 39节点DAG + aigu 策略 + pc-* CLI + TickFlow/量价/打板适配器 |
| v0.0.16 | 架构重构（9→5 模块 + 统一 HTTP 层）+ H2 两库合并 + mootdx 新版协议适配 |
| v0.0.15 | 数据层确定性 + REL_MOMENTUM 相对强度 + 回测可复现性 + freeway 1.3.8 + H2 2.4.240 |
| v0.0.17 | 数据层优化（当日评分复用/缓存防泄漏）+ 择时门控 + aigu 去 TIME_STOP + wavePosition 修复 + 脚本收编 bin/ |
| v0.0.18 | freeway 1.3.8 正式版 + 版本号统一 + K 线前复权数据修复 |
| v0.0.19 | 复权基准时效检测（方案 C）+ 版本号统一 0.0.19 |
| v0.0.20 | 方案 A（真实价 + 复权因子表，K 线零重采）+ 标准复权新基线 |
| v0.0.21 | 艾古观察员接入策略级量化因子 + CLI 流式优化 + 审计全修 |
| v0.0.25 | freeway 1.5.0 升级 + H2 压缩优化 + 评分缓存自动清理 |
