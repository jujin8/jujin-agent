# 工程教训

> 记录那些“当时看起来合理、后来证明会制造长期债务”的决定。每条教训都要能落到下一次变更的检查项上。

---

## L001：架构变更确认后，必须同步删除退场路径，并设定截止条件

**日期**：2026-11-15

**背景**：目标架构收敛为 `App → Nginx → BFF → Agent → Provider` 后，`jujin-gateway`
被明确移出架构，但代码里仍保留了 gateway token 兼容路径：BFF 还能签发
`gateway-token`，Agent 仍会优先使用 gateway token，`LlmGateFilter` 仍把
BFF URL + internal key 当作 LLM 就绪条件。文档写的是“迁移完成前有效”，没有负责人、
没有截止时间、没有退场验收，于是这条路径一直留到单独提出清理才被删除。

**后果**：

- 架构文档和运行代码长期不一致；
- 可选回退路径让所有测试继续通过，没有任何失败信号逼着删除；
- 更危险的是，它掩盖了 Cloud Agent 没有正式配置 `LLM_API_KEY` 的事实，
  删除 Gateway 后才暴露出来；
- 增加了死代码、旧配置和错误的安全/运维预期。

**规则**：

1. **架构确认即退场开始**：架构变更一旦确认移除某个组件，同一次变更必须删除
   它的代码路径、HTTP 端点、配置项、环境变量、测试入口和文档入口。
2. **不允许无期限兼容**：确实需要兼容窗口时，必须同时写明：
   - 负责人；
   - 截止日期；
   - 退场验收命令；
   - 防复活断言。
   没有这四项，就不能以“迁移完成前有效”为理由保留。
3. **同一次变更闭环**：不要只改 `docs/architecture.md` 就把删除留成“下一步”；
   跨仓库的组件（如 BFF + Agent）应在同一组 PR 里完成，或明确拆分顺序和验收点。
   架构文档只能描述已落地或已排期的事实，不能把目标写成现状。
4. **退场后加护栏**：把退场符号加入 `scripts/check-retired.sh`，让旧分支、旧配置
   或后来的人无法静默复活它。
5. **清理必须验证“功能依赖为零”**：主代码中不得再出现退场符号；历史
   `CHANGELOG` / `refactor-state` 中的记录可以保留，但不能有可执行入口。

**最低验收清单**：

```text
[ ] 代码路径删除
[ ] 路由/端点删除
[ ] 配置项/env 删除
[ ] 测试不再引用
[ ] README/架构/部署文档更新
[ ] check-retired.sh 增加防复活断言
[ ] 主代码 grep 无退场符号
[ ] 双端构建/测试通过
```

**判据**：

> 如果删除这个组件后，构建和测试仍然全绿，但代码里还留着它的入口，
> 那就不是“兼容”，而是“没有完成的迁移”。

**本次落地**：

- `jujin-agent` `a4756bf8`：删除 gateway token 通道；
- `jujin-bff` `20327a5`：删除 BFF gateway-token 端点与配置；
- `jujin-agent` `d85ee4b8`：增加 Token Gateway 退场防复活断言；
- `scripts/check-retired.sh` 覆盖 `GatewayTokenRegistry`、`GatewayTokenContext`、
  `CloudGatewayTokenClient`、`GATEWAY_TOKEN_HEADER`、`BFF_GATEWAY`、`gateway-token`。

---

## L002：删别名不能只删映射，必须堵住未知值的静默回退

**日期**：2026-11-15

**背景**：P3 删除策略历史别名（`trend`/`growth`/`valuecontrarian` 等）时，
`StrategyPlugin` 已不再映射，但 HTTP 入口仍有“未知策略回退 `value`”：
批量评分直接按 value 排序，单股评分静默换策略，诊断 `investStyle` 也回退 value。
调用方传旧值会得到 200，看起来“还能用”，实际已经换了策略。

更隐蔽的是测试：`RunBacktestTest` 只把输入从 `trend` 改成 `momentum`，
用例名仍叫“别名规范化”，于是测试全绿但不再验证“别名被拒绝”。

**后果**：

- 旧客户端/脚本不会报错，结果口径悄悄变化；
- 误以为兼容仍然存在，排障时找不到“为什么和以前不一样”；
- 测试制造假覆盖，删除别名的风险没有被真正测住。

**规则**：

1. 删除一个用户可见 id/别名时，列出所有解析入口：HTTP、CLI、工具、配置、磁盘旧数据。
2. 对**非数据迁移**的入口，未知/旧 id 明确失败（400/未知策略），不要静默 fallback。
3. 别名退场测试必须是否定测试：旧值 → 400/未知，新值 → 成功；不能只把输入改成新值。
4. 领域层如果确实保留“未知 → 默认值”，必须在 javadoc 和 API 层分别说明；
   API 层负责拒绝拼写错误。
5. 用 grep 检查别名是否还在测试/文档/前端中作为“可用值”出现。

**最低验收**：

```text
[ ] HTTP/CLI/工具入口对旧别名返回明确错误
[ ] 否定测试覆盖旧别名
[ ] 测试名称与真实行为一致
[ ] 领域层 fallback 有明确注释和边界
[ ] 前端/脚本没有继续发送旧值
```

**本次落地**：`b194a37d` 删除别名；`3c8fb924` 增加 `investStyle`/`strategy`
的 400 收口与 `ApiSupportTest`、`BatchScoringService.knowsStrategy` 负例。

---

## L003：三份“看起来一样”的解析器，迟早会字段漂移

**日期**：2026-11-15

**背景**：`StockScore` 的 JSON 解析曾有三份：批量评分、回测缓存、荐股各一份。
其中荐股侧历史上出现过 `bearStrike`/`roadmapStage`/`consolZone` 参数错位；
旧格式 `compositeScore`、`growthScore`、`roadmapStage=0` 的兜底也不完全一致。
测试里还通过反射调用私有 `parseScoreJson`，只覆盖了其中一份实现。

**后果**：

- 同一份评分文件在不同链路读出不同字段；
- 旧文件在 A 路径能读、B 路径按 0 处理，回测/荐股/缓存结果不一致；
- 反射测试锁住私有实现，重构时反而阻碍合并。

**规则**：

1. 同一种磁盘/事件格式只允许一个解析入口（本次为 `StockScoreJson`）。
2. 一张表/一个 DTO 的字段映射只写一次；调用方只做业务判断。
3. 解析测试覆盖：当前格式、旧格式、字段缺失、真实 0 值、坏 JSON。
4. 不要用反射测试私有辅助方法；把共享解析变成可测试的公共入口。
5. 删除重复实现时，同步删除只服务于旧实现的测试，补新的行为测试。

**最低验收**：

```text
[ ] 生产代码只剩一个 parser
[ ] 旧格式兼容逻辑集中且有注释
[ ] 0/缺失/未知三种语义分开测试
[ ] 反射/重复测试已移除或改为公共 API 测试
```

**本次落地**：`040ac86e` 新增 `StockScoreJson`，删除三份解析；
`StockScoreJsonTest` 覆盖当前/旧格式/roadmap=0/坏 JSON。

---

## L004：实验策略不能注册进生产插件表

**日期**：2026-11-15

**背景**：aigu 一度有 4 个 `StrategyPlugin`：`aigu`（生产基线）、
`pullback`（收紧实验）、`aigu-base`（基座反转实验）、`aigu-nhb`（新高+横盘实验）。
后三者分别 8/12 回退、全程 +11.59%、−23.17%，但为了复用回测链路都被注册进了
`QuantWiring`。结果生产 `strategyIds`、CLI、评分、选股 API 都能选到已否决策略；
README 写“五策略”，`docs/strategy-design` 写“四策略”，AGENTS 又把 `pullback`
写成“正式策略”，三份文档互相矛盾。

**后果**：

- 用户以为实验策略是产品能力；
- 实验代码长期占据 `Mode`/阈值/API/测试分支；
- 文档口径分裂，无法判断哪个才是生产事实；
- “保留为研究设施”变成无 owner、无截止条件的永久兼容。

**规则**：

1. 生产注册表只放已验证的生产策略；实验不注册，走测试/离线 harness。
2. 策略被否决时，同一次变更删除插件类、注册行、`Mode`/API 分支、阈值覆盖、
   测试与文档入口；研究结论留在研究文档。
3. 注册表测试断**精确 id 集合**，不要只断数量；数量相同也可能被替换。
4. 一个策略的“实验记录已否决”和“产品文档称正式”不能同时存在；先对齐证据，
   再决定去留。
5. 删除实验入口时，旧 `mode`/`strategy` 参数明确 400，不静默忽略。

**最低验收**：

```text
[ ] QuantWiring 只注册生产策略
[ ] 注册表测试断言精确 id 集合
[ ] 已否决策略无类/无注册/无 API/无 Mode
[ ] 文档只剩一个生产口径
[ ] 旧参数返回明确错误
```

**本次落地**：`4bfff341` 删除 `AiguBasePlugin`/`AiguNhbPlugin`/`PullbackPlugin`
与实验 `Mode`/API；`dbe6f23e` 对已移除门控模式返回 400。
生产策略恢复为 `momentum/value/garp/aigu`。

---

## L005：用继承复用样板，是最难拆的耦合

**日期**：2026-11-15

**背景**：清理 aigu 时，曾用 `AiguPluginBase` 让几个插件共享 metadata/权重/工厂；
BFF 也有 `BillingHandlers.Internal` / `PaymentHandlers.Internal` 两个抽象基类，
共享鉴权、body、金额解析、错误响应。基类看似省代码，实际把不同生命周期、
不同职责的类绑定在一起；随后为了“少一个继承”又加 `AiguPluginSpec` 组合壳，
在只剩一个实现时仍是空壳。

**后果**：

- 改一个插件的工厂会牵动所有子类；
- 测试/装配必须理解继承链；
- 本来可以独立演化的 metadata、鉴权、请求解析被绑死；
- 为了共享样板引入的抽象，最后往往比重复更难删。

**规则**：

1. 默认：接口表达能力，`final` 类实现；共享行为放进**持有的协作者**或静态纯函数。
2. 不用 abstract class 复用 metadata、guard、body、error 响应这类横切逻辑。
3. 只有语言/框架例外（如 `RuntimeException`）或真正的稳定 is-a 才允许继承。
4. 组合对象只保留真实存在的复用；**只有一个实现时不要保留“未来可能用”的空壳**。
5. 评审时搜索 `extends`；新增业务继承必须解释为什么组合不足。

**最低验收**：

```text
[ ] 没有新增业务 abstract class
[ ] handler 通过持有 guard/helper 组合，不继承
[ ] 共享逻辑有单一落点
[ ] 单实现不保留空壳抽象
[ ] TASTE.md 记录取舍
```

**本次落地**：`4bfff341` 删除 `AiguPluginBase`，`AiguPlugin` 自包含；
BFF `70bb271` 删除两个 `Internal` 基类，改 `InternalKeyGuard` + `BffRequests` +
`Money`/`BffResponses` 组合；BFF 主代码只剩 `BffException extends RuntimeException`。

---

## L006：机械替换和增量编译会制造“假绿”

**日期**：2026-11-15

**背景**：批量清理时用脚本替换方法名，几次把**方法声明**也替换成了
`private static String DataUtils.nvs(...)`、`private static int TradingCalendar...`
之类的非法签名；还有一次 `mvn -pl jujin-local/local-app test` 用了本地仓库里的旧
jar，`LegacyApiRetiredTest` 看到旧构造器而失败，但全 reactor 编译后其实是新代码。
另外测试数在过程中从 1993 → 1989 变化，文档里的数字如果提前手改就会再次漂移。

**后果**：

- 机械替换可能编译失败，甚至更糟：测试仍在跑旧 class；
- `-pl` 未带 `-am`/未 install 时，依赖可能来自旧快照；
- 文档测试数、模块数、状态与真实构建不一致；
- “看起来全绿”不代表当前工作树被验证过。

**规则**：

1. 批量替换只替换**调用/引用**，不要直接替换裸方法名；替换后先 `git diff` 检查声明。
2. 每次批量变更后先 `test-compile`，最终以**全 reactor clean verify**为准。
3. 单模块测试用 `-pl ... -am` 或先 install；不要用旧本地 jar 的结果判断当前源码。
4. 测试数量/基线只在最终全量跑完后更新；不要先写预期数字。
5. 收尾检查：`git diff --check`、`rg` 退场符号、`mvn -o clean ... verify`。

**最低验收**：

```text
[ ] 批量替换后签名/imports 已人工检查
[ ] 全 reactor clean verify 通过
[ ] 文档数字来自本次构建
[ ] 没有旧 class/旧 schema 残留
```

**本次落地**：清理过程中多次用 `mvn -o ... test-compile` 捕获脚本破坏；
最终 `mvn -o clean -DskipFrontend=true verify` 为 1989 tests / 0 failed / 3 skipped。

---

## L007：测试会污染全局状态，配置测试尤其要保存/恢复

**日期**：2026-11-15

**背景**：`BffConfigTest` 设置 `BFF_JWT_ISSUER` / `BFF_AGENT_JWT_ISSUER`
后没有恢复，测试结束后会污染同一 JVM 的其他配置测试；支付/账单测试还需要
真实 PostgreSQL，跑完留下 `bff_it` schema。

**后果**：

- 测试顺序变化时偶发失败；
- 本机后续测试读到上一条用例的 issuer；
- 数据库 schema 越积越多，下一次全量测试被旧状态干扰。

**规则**：

1. 测试触碰 `System.setProperty`/环境变量时，`@BeforeEach` 保存、`@AfterEach` 恢复
   **所有相关键**，不能只恢复一半。
2. 配置测试尽量用局部构造器/显式参数，减少全局状态。
3. 真实 PostgreSQL 测试使用独立 schema，跑完立即 drop；不要依赖“下次会清理”。
4. 并发/异步测试不要共享静态可变缓存；需要时按用例隔离。

**最低验收**：

```text
[ ] 所有 setProperty 都有对称 restore
[ ] 测试 schema 已清理
[ ] 随机/全量运行不依赖用例顺序
```

**本次落地**：BFF `3937144` 恢复四个 JWT 配置属性；测试后清理 `bff_it`。

---

## L008：AGENTS.md 是工作指南，不是变更日志

**日期**：2026-11-15

**背景**：`AGENTS.md` 一度膨胀到 295 行，混入了大量一次性调优数字、历史实验、
逐工具迁移细节和已退场策略故事。随着代码变化，文档里的节点数、测试数、策略名
和“正式/实验”口径开始漂移；最后只能再做一次专门精简。

**后果**：

- 新人读不到当前规则，只看到历史；
- 同一事实在 AGENTS/README/CHANGELOG/refactor-state 多处维护；
- 文档越长，越容易保留“已退场但仍像现行”的段落。

**规则**：

1. AGENTS 只放**当前必须遵守**的约束、命令、边界和文档入口；
2. 历史过程、精确调优数字、已否决策略写 `CHANGELOG.md` / 研究文档 / `docs/refactor-state.md`；
3. 一处事实只维护一份，其他位置链接过去；
4. 每次架构/注册表/配置变化，同步检查 AGENTS 是否出现旧口径；
5. 精简时优先删“历史解释”和“重复细节”，保留可执行规则与验收命令。

**本次落地**：`47666a51` 把 AGENTS 从 295 行压到 167 行，保留硬约束、构建/JJ_DATA、
配置、架构、账户/存储、工具/记忆/接地、诊断/回测、API、真实语料门槛和文档索引。
