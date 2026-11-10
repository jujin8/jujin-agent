# 目标结构与迁移方案（2026-11-11）

> 这份文档是**北极星**，不是排期承诺。每一步都允许中途停在"比现在更接近"，不允许
> 为了对齐图纸而做没有收益的搬动。
> 评估背景见 `architecture-evaluation-2026-11-10.md`，已完成的清账见 `refactor-state.md` 的 M1。

## 0. 从本质推出的结构

| 模块 | 一句话职责 | 依赖 |
|---|---|---|
| `kernel` | 循环、模型端口、intent、预算、取消。**零内部依赖** | — |
| `effects` | 工具契约 + 效果分类（READ/NETWORK/WRITE）+ 审批 + 审计 | kernel |
| `tools` | 具体能力，**薄**：只声明"我要什么效果"，长活返回 run 句柄 | kernel, effects, world, memory |
| `runs` | 长任务原语：提交 → 进度 → 结果 → 取消 | kernel |
| `flow` | DAG 解释器：读图定义、跑节点、断点重放 | kernel, effects |
| `nodes` | 节点库：分析师 / 辩论 / PM。不认识调度 | effects, world, prompts |
| `prompts` | 提示词装配与预算（按用途分：决策 / 侦察 / 复盘） | kernel |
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

---

## 1. 迁移顺序与理由

按"**偏离本质的距离**"排，不按省事排。每一步都可独立上线、可回滚、有反向验证。

### S1 · `runs` 原语（价值最高，风险最高）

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

### S2 · `effects` 抽出

**为什么第二**：S1 之后"工具只声明效果"才成立；现在效果分类藏在 `runtime.tool` + `harness.approval` 两处。

**做什么**：`Tool/ToolSpec/ToolPolicy/Sensitivity/ApprovalPolicy` 收进 `effects`；审批从 `harness` 移到 `effects`，
`harness` 只负责"一轮里发生了什么"。

**验收**：`effects` 不依赖 `delivery`/`world`；`harness` 不再 import 审批类型（断言）。
反向验证：在 harness 里塞一个审批 import → 红。

### S3 · `assess` 三分：`prompts` → `flow` → `nodes`

**顺序**：先 `prompts`（最容易，收益立竿见影），再 `flow`（解释器与图定义），最后 `nodes`。

- **S3a `prompts`**：把 `render.PmPrompt`、`PromptRules`、各分析师系统提示、诊断提示的装配收到一处，
  按**用途**（决策 / 侦察 / 复盘）而不是按节点组织。断言：其它模块不得自己拼 system prompt。
- **S3b `flow`**：`AnalyseGraph`/`GraphSetup`/`TaskGraphDriver`/`CompletenessGate`/`QualityGuard` 收进 `flow`，
  只依赖"节点接口"（`DagNode`）与 `kernel`。断言：`flow` 不依赖 `nodes`。
- **S3c `nodes`**：分析师/辩论/PM/反思等节点实现，依赖 `effects`/`world`/`prompts`。

**验收**：换一张图（JSON）不需要动 `nodes`；加一个分析师不需要动 `flow`；改措辞不需要动两者。
三条都能用断言钉（`flow` 的 import 面、`nodes` 对图定义的依赖）。

### S4 · `judgment` 独立

**为什么**：这个 agent 的价值在"判断被兑现"。现在校准、回填、履历、经验分居四处，
谁都能改、谁都不负责闭环。

**做什么**：`ConfidenceCalibrator`、`PmProfile`、`LedgerBackfill`、playbook 沉淀收进 `judgment`；
对外只经端口（写账本 / 读履历 / 取校准），不直接吃 store。

**验收**：`judgment` 不依赖 `delivery`；其它模块读校准必须经它（断言）。

### S5 · `memory` 作用域门面

**做什么**：只做 **API 收口**——一个 `Memory` 门面 + 四个作用域枚举（turn / session / account / public），
物理实现仍留在 `storage` 与现有模块。**不合并模块**，因为"合并四个 artifact"是形式，
"回答'这个状态该写到哪个作用域'"才是本质。

**验收**：新增一处写入时，能从门面一眼看出它属于哪个作用域；上层不得直接依赖具体 store（棘轮式断言，从 0 开始）。

### S6 · 时钟（可选，最后）

`scheduler` 的"触发"与"任务定义"分开：触发留在 `delivery`，任务定义随其所属域走
（诊断复盘 → `judgment`，采集 → `market`）。**不新增模块**。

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
