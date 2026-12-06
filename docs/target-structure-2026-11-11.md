# 目标结构与迁移方案（2026-11-11）

> 这份文档是**北极星**，不是排期承诺。每一步都允许中途停在"比现在更接近"，不允许
> 为了对齐图纸而做没有收益的搬动。
> 评估背景见 `architecture-evaluation-2026-11-10.md`，已完成的清账见 `refactor-state.md` 的 M1。

## 0. 从本质推出的结构

| 模块 | 一句话职责 | 依赖 |
|---|---|---|
| `runtime` | 循环、模型端口、intent、预算、取消。**零内部依赖** | — |
| `effects` | 工具契约 + 效果分类（READ/NETWORK/WRITE）+ 审批 + 审计 | runtime |
| `tools` | 具体能力，**薄**：只声明"我要什么效果"，长活返回 run 句柄 | runtime, effects, world, memory |
| `runs` | 长任务原语：提交 → 进度 → 结果 → 取消 | runtime |
| `flow` | DAG 解释器：读图定义、跑节点、断点重放 | runtime, effects |
| `nodes` | 节点库：分析师 / 辩论 / PM。不认识调度 | effects, world, prompts |
| `prompts` | 提示词装配与预算（按用途分：决策 / 侦察 / 复盘） | runtime |
| `memory` | 记忆作用域阶梯：turn → session → account → public | storage |
| `market` `content` `indicators` | 外部世界访问，**只读**、无副作用 | storage |
| `judgment` | 决策 → 结果 → 校准 → 经验 | storage, memory |
| `storage` | 物理存储与 schema（不变） | — |
| `delivery` | HTTP / SSE / TUI / 时钟触发 | 全部（壳） |

### 四条硬约束（比模块名重要）

1. **`tools` 不得有阻塞式长活**：工作超过一轮预算 → 提交 `runs`，工具立刻返回句柄。
2. **`world` 侧只读**：`market`/`content`/`indicators` 不得有副作用，写只能经 `storage`/`memory`。
3. **一轮里只有一处非确定**：`prompts` 是唯一装配 prompt 的地方。
4. **`judgment` 是一条闭环**：写入、回填、校准、沉淀共享一个变更理由。

### 命名：`runtime` 不叫 `kernel`

沿用现有模块名 `jujin-agent-runtime` ↔ `com.jujin.agent.runtime`。三条理由：

1. **它在目标结构里仍然准确** —— 循环、模型端口、预算、取消都是"执行期原语"。`kernel` 是 OS 隐喻，
   暗示"被上层调用的内核"；我们是 agent 的执行外壳，`runtime` 更贴。
2. **`kernel` 并不更小** —— S2 抽走工具契约与审批后，`runtime` 会自动瘦身成"循环 + 模型 + 事件 + 上下文"，
   那时它比现在更像 runtime，而不是更不像。
3. **改名的成本有前车之鉴** —— `analyst → assess`（144 文件）、`data → market`（131 文件）
   各花了一轮。这次不带来任何结构调整，属于纯收益为零的搬动。

> 这条选择不影响任何依赖方向或断言。

---

## 1. 迁移顺序与理由

按"**偏离本质的距离**"排，不按省事排。每一步都可独立上线、可回滚、有反向验证。

### S1 · `runs` 原语（✅ 已完成 2026-11-11，见 refactor-state 的 M2）

**为什么先做**：`deep_diagnosis.invoke()` 现在同步跑完整 40 节点 DAG，一次调用占住整轮数分钟，
多只还串行。这直接违反本质"一轮有边界"——不是性能问题，是**形态错了**。

**做什么**
- `runs` 给出 `submit(work) -> RunHandle`、`status`、`result`、`cancel`，句柄持久化（复用 `runtime/` 的瞬态目录）
- `deep_diagnosis` 改为：提交 run → 返回 `runId` + 预期耗时 + 如何观察
- 新工具 `run_status` / `run_result`；`delivery` 的 SSE 只转发 run 事件，不再由能力自己推
- 取消沿用 `AgentLoop` 的取消信号，传播到 DAG 线程池

**垂直切片（先做这个）**：只让 `depth=full` 走 run，`light` 保持同步。跑通再统一。

**验收**
- 一轮对话中提交诊断后，**下一次模型调用在秒级发生**（不是等诊断跑完）
- 断言：`tools` 模块**不得直接调用 `flow` 引擎**（`deep_diagnosis` 只依赖 run 端口）
- 反向验证：把一处调用改回同步 → 断言红

**痛点**：`DiagnosisCheckpoint` 的断点恢复要与 run 生命周期对齐；unattended 场景下 run 失败必须留下可查结果。

**落地结果**（六步，每步一批提交、跑棘轮与全量 verify）：

| 步 | 内容 | 状态 |
|---|---|---|
| 1 | `runtime.run` 契约（七态 + 快照 + 端口） | ✅ |
| 2 | `storage.db.FileRunStore`（原子写 + 重启改写残留） | ✅ |
| 3 | `DiagnosisRunService`（提交即返回、终态带原因） | ✅ |
| 4 | 工具面切换（full 提交 run、新增 `run_status`） | ✅ |
| 5 | 两条断言（`full(` 只许在 RunService、不得裸建线程） | ✅ |
| 6 | 容器级验收（启动改写 + 新 run 跑通 + 工具面接上） | ✅ |
| **S1b** | **取消**（先做"取消即失败"，真中断待形态验证后再做） | ✅ 取消即结果作废（契约 + 工具 + HTTP） |

#### S1 可执行清单（垂直切片：只让 `depth=full` 走 run）

**切片原则**：只改一条路径，其余不动；失败时把 `deep_diagnosis` 的 full 分支切回同步即可回滚。

##### 0. 落点与复用（先定，不写码）

- 端口放 `runtime` 的新包 `runtime.run`（runtime 零依赖，所以**端口在 runtime、实现在 storage**）
- 持久化放私有根 `runtime/runs/<runId>.json`（`StoragePaths` 已有 `runtime/` 瞬态区）
- **照抄而不是新造**：`quant.backtest.BacktestJobService` 已经是 `submit → Accepted(runId) | Rejected(status,msg)`
  + `status(runId)` 的形状；进度登记复用 `app.scheduler.TaskProgress`（`begin/enter/end/snapshot`）。
  本切片**不抽公共作业基类**（等第二个消费者出现，符合既有判据）

##### 1. run 的契约（`runtime`）

**先核对过 cindy 的两个 run 契约**（不是三态，是两套）：

| 位置 | 状态数 | 取值 |
|---|---|---|
| `maker-scheduler/src/types.ts`（定时任务 run） | **6** | `running / success / failed / aborted / interrupted / skipped` |
| `maker-core/agents/pi/pi-subagent-runs.ts`（子代理 run） | **5** | `queued / running / completed / failed / stopped` |

真正值得抄的不是个数，是它的**切分位置**（原注释写得比代码更清楚）：

- **`aborted` 与 `interrupted` 分开** —— 前者是用户暂停/调度器 stop 主动中断，
  后者是"app 崩溃时残留为 running、下次启动由 `Scheduler.start()` 统一改写"。
  两者都是终态，但**对外的可信度不同**：自己停的是决定，环境弄死的是事故。
- **`skipped` 是一个独立终态** —— 前置脚本 exit 2 拦截、本轮**根本没启动**。
  它既不是成功也不是失败，伪装成任何一边都是假信息。
- **`queued` 与 `running` 分开**（子代理那套）—— 排队与执行对用户是两个事实。
- **"生而已读"**：`aborted`/`skipped` 落库自带 `readAt`，不产生未读红点 ——
  不是所有终态都值得打扰用户。

据此把本项目的 `RunStatus` 定为 **7 态**（比初稿多两态）：

```
QUEUED | RUNNING | SUCCEEDED | FAILED | CANCELLED | INTERRUPTED | SKIPPED
```

| 态 | 含义（本项目对应物） |
|---|---|
| `QUEUED` | 已提交、等线程/预算（与"在跑"分开） |
| `RUNNING` | DAG 正在跑 |
| `SUCCEEDED` / `FAILED` | 正常完成 / 有结果但报错 |
| `CANCELLED` | 用户或 unattended 策略主动取消 |
| `INTERRUPTED` | 进程重启时由启动钩子把残留 `RUNNING` 改写（**不假装还在跑**） |
| `SKIPPED` | 前置检查拦下（市场休市 / 数据不全 / 同一标的已有在跑的 run）——**没启动**，不是失败 |

### 七态 ↔ 那个「三态」的对应（2026-11-11 核对并落地）

cindy 的「三态」是**一次插话（steer）的三种结局**，藏在一个三层判定里（要不要排队 → 派发边界是否被占 → 这次插话成没成）：

```ts
{ kind: 'steered' }
| { kind: 'queued'; reason: 'NO_ACTIVE_TURN' | 'STEER_UNSUPPORTED'
                        | 'INPUT_BOUNDARY_BUSY' | 'STEER_UNCERTAIN' }
| { kind: 'gone' }
```

本项目 run 的七态与它**不是同一对象，但同一原理**——"没做成"必须带原因，而且"还在队里"要单列：

| cindy steer 三态 | 本项目 run 七态 | 共同点 |
|---|---|---|
| `steered`（插进去了） | `SUCCEEDED` / `FAILED`（真跑了，成或不成） | 都是"发生了"；成/不成是两个事实 |
| `queued(reason)`（没插成，仍在队里） | `QUEUED`（已提交未执行） | **"在队里"既不是成功也不是失败**，单列一态 |
| `gone`（已经不在队里） | `CANCELLED` / `INTERRUPTED` / `SKIPPED`（没做成，但性质不同） | 都以原因区分：自己停的 / 环境弄死的 / 没启动 |
| （cindy 的四个回落原因） | 见上：`CANCELLED` 用户或策略主动、`INTERRUPTED` 进程重启改写、`SKIPPED` 前置检查拦下 | **每个"没做成"都要说明是谁、为什么** |

两处差异是刻意的：

- run 比 steer 多一个 `QUEUED→RUNNING` 的**执行期**（steer 是瞬时的，要么插进去要么回队）；
- run 把 cindy 的"消失"拆成三种，因为**"没启动"和"启动后挂了"要查的地方完全不同**。

> 附：本项目 `harness.loop.RejectReason`（`BUSY | NOT_DEFERRABLE`）只移植了 cindy 那条链里"带原因"的一半，
> `SteerMailbox.offer` 目前返回单一形状，还没有 `steered / queued / gone` 的区分 ——
> 这是将来"排队/插话"落地时要补的另一半。

> **同一个原理的另一个对象**：2026-11-08/09 那轮我核对过 cindy 的「三态」，
> 它其实是三层判定，最内层就是**一次 steer 的三种结局**（现在源码里仍是这个形状）：
>
> ```ts
> { kind: 'steered' }
> | { kind: 'queued'; reason: 'NO_ACTIVE_TURN' | 'STEER_UNSUPPORTED'
>                         | 'INPUT_BOUNDARY_BUSY' | 'STEER_UNCERTAIN' }
> | { kind: 'gone' }
> ```
>
> 做成了 / 没做成但**还在队里（带原因）** / 已经不在队里了 —— 三者分开说。
> 我们的 `RejectReason`（`BUSY | NOT_DEFERRABLE`）只移植了一半，`SteerMailbox.offer`
> 现在返回单一形状；当时在 javadoc 里写了"随积压（排队）落地再分叉"。run 的七态是
> **同一条原理用在另一个对象上**：状态少不是优点，少一个就多一处"两件不同的事说成同一件"。

- `RunHandle`：`runId / kind / status / startedAt / finishedAt / summary / error`
- `RunStore` 端口：`create(kind, accountId, meta) → runId`、`markQueued/markRunning(id)`、
  `finish(id, status, summary, error)`、`get(id)`、`progress(id)`
- 断言（沿用已有的"零内部依赖"检查，无需新增）

> 状态少不是优点。**少一个状态，就多一处"两件不同的事说成同一件"** ——
> 这个项目今天已经在这上面栽了两次（诊断失败说成"暂无风险"、守卫静默通过）。

##### 2. 持久化实现（`storage`）

- `FileRunStore`：一次原子写整份 run 文件（`AtomicFile`）
- **进程重启语义**：启动时把残留的 `RUNNING` 改写成 `FAILED(interrupted)` —— 不假装它还在跑
- 验收单测：写入 → 重开 → 状态为 `FAILED(interrupted)`（模拟崩溃）

##### 3. `DiagnosisRunService`（`abilities/diagnosis`）

- `submit(accountId, code, market, style, depth=full) → runId`：**立即返回**，实际执行在虚拟线程
- 执行体内：`graph.full(...)` + `TaskProgress` 记步 + 完成后 `finish(SUCCEEDED, 摘要)`；异常 → `FAILED(原因)`
- 验收：提交耗时 < 100ms；状态机 `PENDING → RUNNING → SUCCEEDED`；异常路径 `FAILED` 且 `error` 非空

##### 4. 工具面（`abilities/diagnosis`）

- `deep_diagnosis`：`depth=full` 分支改为「提交 → 返回 runId + 怎么看结果」；`depth=light` **保持同步不变**
- 新增工具 `run_status(runId)`：状态 / 耗时 / 摘要；**七种状态的措辞必须可区分**，
  尤其这三组不能混：`RUNNING` vs `QUEUED`（在跑 vs 在排队）、`CANCELLED` vs `INTERRUPTED`
  （我们停的 vs 环境弄死的）、`SKIPPED` vs `FAILED`（没启动 vs 启动后挂了）
- **取消不做**（记入 S1b）：取消要穿透 DAG 线程池，先确认 run 形态被接受

##### 5. 新断言（先反向验证再启用）

| 断言 | 内容 | 反向验证 |
|---|---|---|
| a | `graph.full(` 只允许出现在 `DiagnosisRunService`；`DiagnosisAbility` 不得直接调 | 把调用改回工具内同步 → 红 |
| b | `abilities` 主源码不得裸建线程/池（`new Thread(`、`Executors.`）—— 执行必须经 runs | 塞一行 `Executors.newSingleThreadExecutor()` → 红 |

##### 6. 验收（可测口径）

1. 单测：提交不等完成；状态机；失败落盘；重启后 `interrupted`
2. 集成：`ContainerWiringTest` 里提交一个 stub run 并轮询到 `SUCCEEDED`
3. `mvn -o clean verify`（含前端）BUILD SUCCESS，测试数 ≥ 1303
4. CI 绿；`refactor-state.md` 记一条（做了什么 / 为什么先做这个 / 可测变化）

##### 7. 本切片明确不做

取消、多只并行、SSE 事件改形状、`effects` 抽取、`memory` 门面 —— 它们各自等到能独立验证时再做。

### S2 · `effects` 抽出（S1b 之后）

**为什么第二**：S1 之后"工具只声明效果"才成立；现在效果分类藏在 `runtime.tool` + `harness.approval` 两处。

**做什么**：`Tool/ToolSpec/ToolPolicy/Sensitivity/ApprovalPolicy` 收进 `effects`；审批从 `harness` 移到 `effects`，
`harness` 只负责"一轮里发生了什么"。

**验收**：`effects` 不依赖 `delivery`/`world`；`harness` 不再 import 审批类型（断言）。
反向验证：在 harness 里塞一个审批 import → 红。

### S3 · `assess` 三分：`prompts` → `flow` → `nodes`

**顺序**：先 `prompts`（最容易，收益立竿见影），再 `flow`（解释器与图定义），最后 `nodes`。

- **S3a `prompts`**：把 `render.PmPrompt`、`PromptRules`、各分析师系统提示、诊断提示的装配收到一处，
  按**用途**（决策 / 侦察 / 复盘）而不是按节点组织。断言：其它模块不得自己拼 system prompt。

  **落地结果（2026-11-11）**：收口的是**装配**，不是正文 ——
  `render.SystemPrompts.system(body, caps…)`（纪律块在前）与 `.user(body, caps…)`（追加在末尾，
  给定向追问/复盘这类单轮用户消息），17 处装配全部改走它；`check-packages.sh` ⑨ 钉住
  "`assess/render` 之外不得出现 `PromptRules`"，并要求四个会拼提示词的包各自有调用点（扫不到就红）。
  顺带消掉 `render ↔ analyst`、`render ↔ debate` 两个包级环：`ReportGenerator` 改用
  `core.AnalystRole`，PM 的用户消息块搬进 `render.ContextBlocks` / `render.DebateSummarizer`。
  **正文仍住在节点类**（8 个分析师各一个 `prompt(Market)`），跟 S3c `nodes` 拆分一起搬，
  所以"改措辞不需要动两者"这条验收还没到。
- **S3b `flow`**：`AnalyseGraph`/`GraphSetup`/`TaskGraphDriver`/`CompletenessGate`/`QualityGuard` 收进 `flow`，
  只依赖"节点接口"（`DagNode`）与 `runtime`。断言：`flow` 不依赖 `nodes`。

  **落地结果（2026-11-11）**：原 `assess.graph` 撤销，拆成 `flow`（图机：driver + `GraphSource`
  + 归因拦截器，**只认名字**）与 `assembly`（`PipelineAssembly` + `AnalyseGraph`，唯一认识实现的地方）。
  **两处与原计划的偏差**，都是照实况判的：
  1. `CompletenessGate`/`QualityGuard` 归 `node` 而不是 `flow` —— 它们产出 `NodeOutput`、
     读管线的键契约，是**节点**；放进 `flow` 会让图机重新认识节点，与本节目的相反。
  2. 反转点不止"flow 不依赖 nodes"：名字表由 `TaskProvider` 提供，分析师从容器
     `List<Analyst>` 自动展开。所以"加一个分析师"只动接线，"加一个任务"只动 provider，
     装配器（`PipelineAssembly`）两边都不用改。
  断言是 `check-packages` ⑩（含"扫不到就红"），反向验证过。
- **S3c `nodes`**：分析师/辩论/PM/反思等节点实现，依赖 `effects`/`world`/`prompts`。

  **落地结果（2026-11-11）**：做的是这一条的**边界**，不是搬家 —— 节点包本来就分好了，
  问题是它们各自揣着提示词正文。现在正文全在 `render`：
  `AnalystPrompts`（7 位分析师 + 2 个提取器 + 分析师系统的装配/追问消息）、
  `DebatePrompts`（多空/风险/中立/观察员）、`ManagerPrompt`（经理）、
  加上已有的 `DiagnosisPrompts`/`PmPrompt`；`AnalystBase.prompt` 变 `final`，按角色取。
  顺带把 `DebateBullBear.buildAnalystReportContext` 搬进 `ContextBlocks`，切掉
  `analyst → debate` 的反向依赖（它是渲染，不是辩论）。
  断言：⑨ 收紧到"`SystemPrompts` 调用只在 render"，⑪ 新增"节点包里没有 text block"，
  两条都反向验证过；`AnalystPromptsTest` 钉住"七角色 × 三市场都有非空正文""流派只影响基本面"。
  **没做**：`store/DiagnosisMemory` 的 3 段记忆模板（属数据层展示口径，不随提示词走）。

**验收**：换一张图（JSON）不需要动 `nodes`；加一个分析师不需要动 `flow`；改措辞不需要动两者。
三条都能用断言钉（`flow` 的 import 面、`nodes` 对图定义的依赖）。

### S4 · `judgment` 独立

**为什么**：这个 agent 的价值在"判断被兑现"。现在校准、回填、履历、经验分居四处，
谁都能改、谁都不负责闭环。

**做什么**：`ConfidenceCalibrator`、`PmProfile`、`LedgerBackfill`、playbook 沉淀收进 `judgment`；
对外只经端口（写账本 / 读履历 / 取校准），不直接吃 store。

**验收**：`judgment` 不依赖 `delivery`；其它模块读校准必须经它（断言）。

**落地结果（2026-11-11）**：新模块 `jujin-agent-judgment`，收进 `LedgerBackfill` / `LedgerStats` /
`ConfidenceCalibrator` / `PlaybookGenerator`，依赖只有 `storage` + `ledger` + `quant` + 框架。
断言落在 `check-retired.sh` 的层规则（12 个方向全禁），反向验证过。
两处**刻意不搬**：`LedgerImport`（数据入口，不是判断闭环）、`PmProfile`（档案要带
`InvestStyle`，搬过去会让 judgment 反向依赖 assess —— 方向应是 `assess → judgment`）。

### S5 · `memory` 作用域门面

**做什么**：只做 **API 收口**——一个 `Memory` 门面 + 四个作用域枚举（turn / session / account / public），
物理实现仍留在 `storage` 与现有模块。**不合并模块**，因为"合并四个 artifact"是形式，
"回答'这个状态该写到哪个作用域'"才是本质。

**验收**：新增一处写入时，能从门面一眼看出它属于哪个作用域；上层不得直接依赖具体 store（棘轮式断言，从 0 开始）。

**落地结果（2026-11-11）**：做成了**归属账本**而不是通用门面 —— `storage.memory.MemoryCatalog`
逐条登记每处落盘状态的 `scope` / `owner` / 保留口径 / 已知风险，`MemoryScope` 定判据
（并加了第五个 `INSTANCE`：`runtime/` 的运行态既不属于账户也不属于公共知识）。
不做门面的理由：四种作用域的读写强行收成一个接口，等于要求所有 store 都长成键值对，
而它们有的是 JSON 文档、有的是 SQLite 表、有的是目录树 —— 形式统一、语义丢失。
**验收怎么落地**：`MemoryCatalogTest` 反射扫 `StoragePaths` 的常量，新增一处未登记即红并点名
（反向验证过）；"上层不依赖具体 store" 由 ⑥ 承担，本轮从 `abilities/app` 扩到 `harness/session`。
清点还挖出三处真实的账户串味（诊断记忆 / 诊断历史 / 预警）。2026-11-11 已全部
分区到 `accounts/<id>/`，旧位置只在首次启动做一次迁移；`MemoryCatalog.withRisk()`
为空，诊断记忆/历史/预警的账户隔离测试均已绿。

### S6 · 时钟（可选，最后）

> ⚠️ **本节原先标题与正文不是一件事**：标题写"时钟"，正文写的是调度器的触发/定义分离。
> 2026-11-11 按标题做了时钟；调度拆分也已在同一轮完成，结果见本节下面的原正文。

**落地结果（2026-11-11）**：`java.time.Clock` 成为容器里的时间端口（时区用系统默认 ——
换 UTC 会让 A 股用户在北京时间 08:00 前拿到"昨天"）。业务日期类的四处（诊断记忆过期、
旧条目推算过期日、诊断历史缓存命中与 asOf 兜底）改为注入时钟。断言 ⑫：`judgment` 与
`assess/store` 不得直接 `LocalDate.now()`。`Instant.now()` 那种时间戳不在此列 ——
注入它只增加噪声。
顺手修掉一个真 bug：`LedgerBackfill` 的角色判责用墙上时间、决策回填用调用方日期，
回放时落成两个日期；改成透传。**这个不需要时钟，需要的是"别自己取时间"。**

#### 原正文（调度器拆分）—— 已做（2026-11-11）

`scheduler` 的"触发"与"任务定义"分开：触发留在 `delivery`，任务定义随其所属域走
（诊断复盘 → `judgment`，采集 → `market`）。**不新增模块**。

**落地结果**：`MarketCollectionTasks`（market）/ `PrecomputeTasks`、`BatchScoringTask`（quant）/
`RetentionSweep`（storage）承接原本写在调度器里的业务步骤；`ScheduledTasks` 283 → 176 行，
只留顺序、进度与通知。两处按实况调整：**复盘**仍由 `assess` 的 `DiagnosisEngine.resolveAllPending()`
承担（judgment 不得依赖 assess，这是 S4 定下的方向），调度器只是那一行的调用方；
**评分问回测**这条依赖被 `check-packages` ② 拦下，改成 `quant.contract.BacktestLoadPort` 端口。

---

## 2. 每一步的共同验收

1. `mvn -o clean verify`（含前端）BUILD SUCCESS，测试数**不减少**
2. 五道守卫全绿；本步新增的断言**先反向验证**（造违规 → 红 → 恢复 → 绿）
3. CI 绿（push 后自动跑）
4. `docs/refactor-state.md` 记一条：做了什么、为什么是这一步先做、可测的变化

## 3. 明确不做

- **不合并 `market` 与 `content`**：都属于"world"，但变更理由不同（上游 API vs 网页/文档格式）。
  "world 只读"是**约束**，不是模块。
- **不为对齐图纸搬空壳**：没有第二个消费者的端口不建；没有收益的搬家不做。
- **不动 `storage` 的 schema 唯一来源**：物理与语义分居是这个仓库最扎实的一层。
- **不追求一次到位**：目标结构图可以长期不被完全达成，每一步只要求"更接近且更好用"。

## 4. 风险与已知痛点

| 风险 | 说明 | 缓解 |
|---|---|---|
| run 与断点恢复的耦合 | `DiagnosisCheckpoint` 假设同步栈 | 先只让 full 档走 run，断点恢复路径暂缓 |
| 取消传播 | run 取消要穿透 DAG 线程池 | 复用 `AgentLoop` 取消信号，先做"取消即失败"再精细化 |
| SSE 语义变化 | 进度不再由能力推 | `delivery` 统一转发 run 事件，前端只认一种事件形状 |
| `memory` 门面变成大杂烩 | 四个作用域语义不同 | 只收 API、不合并实现；门面只回答"写哪里" |

## 5. 一句话

结构不是画出来的，是**约束长出来的**：先把"长活不能住在一轮里"和"读可缓存、写必审计"
变成断言，模块会自己收敛到该有的样子。
