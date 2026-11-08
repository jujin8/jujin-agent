# 重构进度与上下文（截至 2026-11-09）

> 这份文件的目的：**新开会话时先读它**，不必重新翻代码与历史。
> 每完成一项就更新对应行与"剩余"段；不确定时以代码与 `mvn verify` 为准。

---

## 0. 当前基线

| 项 | 值 |
|---|---|
| 模块数 | 8（`runtime / data / quant / analyst / abilities / harness / app / cli`） |
| 测试 | **964 个，`mvn -o verify` BUILD SUCCESS** |
| 架构断言 | `scripts/check-retired.sh`（退场符号 + 依赖方向）、`scripts/check-deps.sh`（pom 声明 ↔ 实际引用）——都绑在 `verify` |
| 成品 jar | `jujin-agent-app/target/jujin-agent.jar` 19.1 MB；TUI `jujin-agent-cli-0.1.12.jar` 1.7 MB |

### 构建环境（本机已配好）

- Maven 3.10.0 装在 `~/tools/apache-maven-3.10.0`，`JAVA_HOME` 钉死 `ibm-semeru-open-25.jdk`
- 写进 `~/.zshenv`；brew 镜像已换 USTC（ghcr 在本机只有 11 KB/s）
- **GPG 签名在项目 pom 里关掉**（`maven-gpg-plugin` 的 skip），否则 `mvn install` 会因缺 gpg 失败
- 测试隔离：surefire 注入 `JJ_HOME/JJ_APP` 指向 `target/`，跑测试不再污染真实家目录
- **本机没装 npm/node** ⇒ 必须带 `-DskipFrontend=true`，否则 app 模块在 `frontend-install` 阶段报
  `Cannot run program "npm"`。后端迭代的完整命令：
  `export JAVA_HOME=/Library/Java/JavaVirtualMachines/ibm-semeru-open-25.jdk/Contents/Home && mvn -o -DskipFrontend=true verify`

---

## 1. 已完成

### 数据布局（2026-11-08）

- `StorageLayout`（决策结果）+ `DataRootProbe`（探查器）：**env 优先** → `$APP/data` → 首次初始化；删掉了 `~/.jujin8/data` 这个候选
- marker `.jujin-data-root` 记录布局版本；**版本高于当前 → 拒绝启动**
- 私有根改名兼容：`.jujin8` 优先，只有 `.jujin-agent` 时继续用并提示 `mv`
- 账户 id 统一为 `local`（`AccountContext.LOCAL_ID` 唯一来源）
- 实测：`JJ_DATA` 指向 18 GB 真实数据可用；`moved=0`，一个文件没动

### A 批：止血与清理

| 项 | 内容 |
|---|---|
| A1 | `ApprovalPolicy.unattended(allowlist)`：READ/NETWORK 放行、WRITE 拒绝、**绝不产生 ASK**；`AgentTurn.withApprovals` 派生实例；`ScheduleRunner` 白名单只有 `save_report` |
| A2 | `compositeFor` 改按插件声明的 `ScoreSlot`（`pullback`/`aigu-base`/`aigu-nhb` 曾按 valueScore 排序且完全不筛） |
| A3 | `ProfileHandlers` 的 userId 兜底改为当前账户（曾是字面量 `"default"`，必然 404） |
| A4 | 删 `ModelTier*`、`StyleMatcher`、`StyleBasedStockPicker`（自 init 起无生产消费者）；修 `abilities/package-info` 包名；去 app→cli 死依赖（JLine 曾打进服务端 jar）；修 `HttpModule` 注释谎报 |
| A5 | 删 GraalJS / `run_script` 整个模块：成品 jar **54.2 → 19.1 MB** |
| A6 | 上述符号全部进 `check-retired.sh`，每条都反向验证过会拦 |

### B 批：护栏

- `FactorEngineGoldenTest`：合成 K 线 + 四期财报 → **41 个因子值快照**（覆盖 41/52；缺的由 `TechPrecomputeService` 或年报/一致预期承担）
- `RouteGuardTest`：从容器取真实路由表——条数钉死、无重复 (method,path)、白名单双向一致
- `check-deps.sh`：pom 声明与实际 import 双向比对（一上线就抓出 app 用 analyst 不声明、harness 声明 abilities 零引用）
- `SessionApprovalsTest`：钉死 `/approvals` 契约（按会话隔离、缺参 400）

### D1：消掉第二套工具循环

- `ResearchManager.synthesize` 改用 `AgentLoop`，工具循环不在 HTTP 客户端里
- 删除 `LlmClient.chatWithTools` / `ToolExecutor`（约 50 行）
- 工具补上 `sensitivity`（三个联网工具此前全走默认 `READ`，等于审批闸是空的）
- 工具活动经 sink 翻成 `DiagnosisEvent` 进现有进度流
- 实测：manager `3 轮 / 4 次工具`，两次 `ask_analyst` 追问正常，诊断结论 HOLD 67%

### TUI + 人在环

- `jujin-agent-cli` 补 shade（`Main-Class: TuiMain`），此前根本没打包配置 → `java -jar` 必失败
- 审批闭环打通：`AgentLoop.Outcome` → `AgentTurn.Result` → `TurnRunner` → 会话事件带出 `approvalsAsked`；`ChatHandlers` 按会话构造 `withGrants(confirmWrites(), grants::isGranted)`
- TUI：收到挂起 → 提示工具名 → `y` → 调 `/approvals` → **自动重发**（上限 2 层）
- 实测：`add_to_watchlist` 被拦 → 用户允许 → 重发后真执行

### C1：FactorEngine 拆分

- 2158 → **307 行**；拆出 `FactorCalc` / `FactorContext` / `FactorDataLoader` / `FactorMath`
- **金样本仍绿 ⇒ 41 个因子值一个没变**，这次拆分可信

### C2：回测编排收敛

- 新增 `BacktestJobService`（quant）：提交、校验、并发闸、阈值默认值、持久化**唯一来源**
- `BacktestAbility` 与 `POST /api/backtest/run` 都委托它；删 `BacktestRuns`
- 择时阈值 `DEFAULT_TIMING_FULL/HALF/CAUTION`、`DEFAULT_CAPITAL`、`MAX_YEARS`、`MAX_CONCURRENT` 各只有一份

### C6：门控注册期打标

- `LlmGate` 不再手写 26 条模板 + 8 条硬编码例外；改为 `addLlm` 注册时打标，启动钩子 `install()` 生成匹配器
- "精确命中已注册静态路径"优先于模板匹配 ⇒ 例外表自动得出
- `LlmGateTest` 改为**从真实 HttpModule 派生**，测的是真实装配

### C5：handler 收敛（2026-11-09）

| 子项 | 结果 |
|---|---|
| `try{}` 重复 | **32 处外壳全删**（Precompute 7、MarketQuote 10、MarketData 5、BatchScores 4、BacktestRun 4、BatchRun 2） |
| 账户 id 取值 | `accounts.current().accountId()` **32 处** → `AccountStore.currentId()` |
| 市场维度 | 行情/批量/自选/K线/指标 **五类资源各一个基类**，CN/US/HK 各一行 lambda 说明"怎么取数" |

- 那层 `catch (Exception e) { ApiSupport.fail(ctx, e); }` 与全局 ErrorHandler **完全重复**
  （ApiException → 各自状态码，其余 `LOG.error` + 500），handler 本来就会把异常一路抛到它。
  `ApiSupport.fail` 随之删除并进退场断言。**后台虚拟线程里的 catch 不能删** ——
  响应早已提交，那里的异常到不了 ErrorHandler，必须就地记日志 + 发事件。
- 市场 handler 的参数语义差异**保留在各自 lambda**，没有为了整齐抹平：
  CN 的 `bars` 是天数窗口、US 是取最近 N 根、HK 要把 bars 映射成 Yahoo range、
  CN 指标的窗口参数还叫 `days`。基类只管解析参数、序列化、响应与 400 文案。
  行数 258 → 262 基本持平 —— **收益是"每类资源只有一处解析/错误码"，不是行数**。
- 新增 `RouteGuardTest.everyHandlerClassIsInstantiable`：路由注册到抽象类或无 `@Inject`
  构造器的类时测试即红（反向验证过）。注意它**不**用 `container.create()` ——
  单装 HttpModule 会因缺数据模块绑定而让所有 handler 看起来都失败。

### C3：拆装模块（2026-11-09）

| 原文件 | 拆法 |
|---|---|
| `AnalysisModule` 406 → **38 行** | `QuantWiring` / `FlowWiring` / `CapabilityWiring` / `AgentWiring` / `AnalystWiring` / `RuntimeWiring`（+ `AnalysisHealthCheck` 独立成类） |
| `DataModule` 306 → **33 行** | `StorageWiring` / `MarketWiring` / `AdapterWiring` / `DataRuntimeWiring` |

- 切法按**变更原因**，不是按行数：C4 只动 `StorageWiring`，换数据源只动 `AdapterWiring`，
  加定时采集只动 `DataRuntimeWiring`，三者互不影响。
- 跨块状态显式传递：并行 DAG 线程池由 `FlowWiring` 创建、`RuntimeWiring` 在 stop 时关闭。
- **顺序有意保留**：contribute 的注册顺序决定 Extension 默认顺序（分析师列表、能力池、
  策略插件），适配器顺序更是**降级优先级**，不能重排。
- 验证方式：拆分前先把容器里真实装配形状导出成基线（`AnalysisModule` 61 项；
  加 `DataModule` 后 98 项），每拆一步用同一份探针再导一次，**逐行 diff 两次都完全一致**。
- 新增 `ModuleAssemblyShapeTest`：钉死能力 11 / 分析师 7 / 策略 7 / 适配器 21 /
  topic 缓存 6 / 两个模块的 6 个启动钩子，并断言适配器**顺序**与关键 Bean 可解析。
  反向验证：删掉一个能力 contribute → 立刻红。
- `check-retired.sh` 的"编排点唯一性"白名单随 `bind(BacktestEngine)` 从
  `AnalysisModule.java` 搬到 `QuantWiring.java` —— 否则断言拦下的是搬家。
- 顺带修正：能力池注释写"= 10 个"，实际（含 automation）11。

---

## 2. 剩余

| 项 | 内容 | 风险 |
|---|---|---|
| **C4** | 存储收尾：`market_context` 两处 DDL（schema `as_of TEXT` vs Java 内联 `DATE`）、`KlineStore` 9 处 `.bin` 残留 | **高**（唯一动 schema 与数据路径，单独一轮验收） |

C4 现在只需动 `StorageWiring`（数据根与各库）与 `KlineStore`，其余装配与它无关。
单独一轮：先做数据快照/备份，再改 schema，再全量 verify + 用真实数据跑一次诊断与回测。

---

## 3. 必须记住的约束

1. **每项做完跑 `mvn verify` 全量**，别只跑单模块。三道护栏是这批重构唯一的兜底。
2. **审批策略**：无人值守用 `unattended`（WRITE 拒绝、绝不 ASK——没人回答会把这一轮永远挂住）；交互式靠客户端传 `hitl:true` 才收紧，不传则全放行（保住没有审批界面的 Web）。
3. **事件顺序不对称**：`AgentLoop` 先发 `finished`，`TurnRunner` 之后才写 `turn_state`。**停止订阅要以 `turn_state` 终态（IDLE / AWAITING_USER）为准**，`finished` 只作兜底——否则会漏掉挂起信息（踩过）。
4. `TimingGate`(75/60/45，下单门控) 与 `StrategyParams.TimingPolicy`(65/50/40，仓位槽位) 是**两个不同机制**，数值不一致不是 bug。
5. `Sessions.main()` 是固定会话 id ⇒ 授权按会话累积、重启才清；多用户/远程部署前必须改成按请求身份。
6. **高危区不要碰**（会作废回测基线）：因子数值/带宽/窗口、财报披露日模型、`AiguPattern` 阈值、`StrategyParams` 各数值、评分缓存版本键、成交/费用/出场顺序、策略 id 与结果文件名。

---

## 4. 小尾巴

- `BacktestAbility:138` 注释仍提已删除的 `BACKTEST_SLOTS`
- `~/.jujin-agent/config.json` 存有 API key 且曾在对话中出现 → **建议轮换**
- Web 前端审批卡片未做（`/api/sessions/{id}/approvals` 契约与测试已就绪）
- `/bt`（回测）尚未在 TUI 实测
