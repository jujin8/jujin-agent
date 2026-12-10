# 系统提示词组织设计

本文记录提示词的层次、装配边界，以及从 Cindy 借鉴后实际落地的部分。原则是
**稳定前缀可缓存、动态内容在尾部、固定文本与装配逻辑分离**。

## 1. 当前结构

| 层 | 位置 | 稳定性 | 作用 |
|---|---|---|---|
| 对话静态正文 | `prompts/chat-core.md` → `ChatPrompt.CORE` | 最高 | 角色、回答/工具/记忆/边界纪律 |
| 对话动态上下文 | `ChatPrompt.build` | 每轮变化 | 今天、周末休市、账户、画像、长期记忆 |
| 跨轮工具台账 | `ToolLedger.promptBlock` → `ChatPrompt.build` | 每轮变化 | 近期工具调用摘要 + evidenceId，不含原始正文 |
| 评估输出纪律 | `prompts/output-rules.md` → `PromptRules.JSON_OUT` | 高 | 所有 JSON 回复的公共前缀 |
| PM 决策纪律 | `prompts/pm-decision-core.md` → `PromptRules.PM_DECISION_CORE` | 高 | DAG/agent 两套 PM 共用 |
| 分析师 JSON | `prompts/analyst-json.md` → `PromptRules.ANALYST_JSON` | 高 | 普通分析师的公共输出块 |
| 评估角色正文 | `prompts/*.md` → `AnalystPrompts` / `DiagnosisPrompts` / `DebatePrompts` / `ManagerPrompt` / `AgentPrompts` | 角色级 | 岗位职责与字段契约 |
| 用户消息正文 | `prompts/followup.md` / `agent-briefing.md` / `diagnosis-reflection.md` | 调用级 | 追问、简报、复盘的固定措辞 |
| PM 上下文 | `PmPrompt.build` + `PromptSections` | 每次诊断 | 行情、财务、论点、记忆、计划、交易、辩论摘要 |
| 计划/交易上下文 | `PlanPrompt` / `TraderPrompt` + `PromptSections` | 每次诊断 | 行情、估值、辩论、计划参数、下游观察块 |
| 经理上下文 | `ManagerPrompt.synthesisInput` + `PromptSections` | 每次诊断 | 记忆、财务、风格、权重表、七份报告 |
| 分析师/辩论上下文 | `AnalystRuntime.contextFor` / `Debate*` / `CatalystHunter` / `AssumptionExtractor` + `PromptSections` | 每次诊断 | 数据正文、记忆、心法、流派、辩论历史 |
| 对话摘要上下文 | `ContextDigest.userPrompt` + `PromptSections` | 每次压缩 | 上一版摘要、待压缩片段、输出要求 |
| 片段装配 | `runtime.prompt.PromptSection/PromptSections` | — | 固定前缀 + 按 order 排序的片段 |
| Markdown 读取 | `runtime.prompt.PromptMarkdown` | — | classpath 资源读取、占位符替换、缺失/fail-fast |

`ChatPrompt.CORE` 从 `prompts/chat-core.md` 读取，静态正文必须逐字稳定；动态内容只能
追加在尾部。`SystemPrompts.system` 把 `PromptRules.JSON_OUT` 作为第一个 section，
`SystemPrompts.user` 把纪律块放在用户消息之后。所有 JSON 系统提示词的角色正文，以及
追问/简报/复盘等用户消息正文，都从 `prompts/*.md` 读取；这些顺序由 `PromptSections`
统一处理，不是排版偏好，而是 exact-prefix 缓存的前提。`PmPrompt`、`PlanPrompt`、
`TraderPrompt`、`ManagerPrompt.synthesisInput`、`AnalystRuntime.contextFor`、辩论/催化/
假设节点和 `ContextDigest.userPrompt` 的上下文数据也都先构造 `PromptSection`，
再由同一个 `PromptSections.assemble` 输出。

## 2. 从 Cindy 吸收并落地的设计

Cindy 的 `SystemPromptSection {name, order, text}` + `assembleSystemPromptSections`
（stable / context / volatile）给了四个可迁移点：

1. **固定前缀 + 有序片段**：jujin 新增 `PromptSection` / `PromptSections`，
   `ChatPrompt` 用 `CORE` + context/memories sections，`SystemPrompts` 用
   rules/body/caps sections；名字与 order 显式，动态段仍排在稳定段之后。
2. **固定文本从代码中分离**：`PromptMarkdown` 从 classpath 读取所有
   `prompts/*.md`；缺失资源直接失败，不静默变成空提示词。
3. **唯一装配点**：`SystemPrompts.system/user` 负责所有 JSON 系统提示词的
   rules/body/caps 顺序；`PromptSections` 是 `SystemPrompts`、`ChatPrompt`、
   `PmPrompt`、`PlanPrompt`、`TraderPrompt`、`ManagerPrompt.synthesisInput`、
   `AnalystRuntime`、辩论/催化/假设节点和 `ContextDigest` 共用的有序片段装配器；
   角色正文和用户消息正文不能各自拼纪律块。
4. **形状/前缀测试**：`SystemPromptsTest` 覆盖全部系统提示词 builder，
   `ChatPromptTest` 锁静态前缀，`PromptSectionsTest` 锁排序/trim/空段，
   `AnalystPromptsTest` 锁角色与纪律块，`PromptMessagesTest` 锁追问/简报/复盘，
   `PmPromptTest` / `ContextPromptsTest` / `ContextDigestTest` 锁 PM、计划、交易、
   经理、对话摘要 section 顺序，`PromptMarkdownTest` 锁占位符/资源失败语义。
   这些目录外的 `ContextBlocks` / `DebateSummarizer` / `DiagnosisMemory` 只生产
   单个数据块，不再自行拼接多个提示词 section。

## 3. 迁移边界

已迁移到运行时 Markdown 的提示词正文：

```text
harness:  chat-core.md
assess:   output-rules.md, manager.md
assess:   analyst-*.md
assess:   diagnosis-plan.md, diagnosis-trader.md, diagnosis-pm.md
assess:   debate-*.md, agent-pm-system.md
assess:   followup.md, agent-briefing.md, diagnosis-reflection.md
assess:   diagnosis-reflection-system.md, diagnosis-reflection-prev.md
assess:   analyst-style.md, plan-market.md
runtime:  context-digest-system.md
```

动态变量通过 `{{name}}` 占位符传入 `PromptMarkdown.load(..., Map)`；模板里未替换的
占位符直接失败。变量值允许包含 `{{...}}`（复盘/报告里可能出现），不会被误判成模板
占位符。`PmPrompt`、`PlanPrompt`、`TraderPrompt`、`ManagerPrompt.synthesisInput`、
`AnalystRuntime.contextFor`、辩论/催化/假设节点和 `ContextDigest.userPrompt` 的段落
由 `PromptSection` 描述、`PromptSections.assemble` 输出；PM 的段落字符数仍单独统计。
分析师的 `buildContext` 等仍返回原始数据视图，但只作为一个 `data` section 进入装配，
不再在外层用字符串拼接；它们不承担输出纪律或最终排版。

## 3.1 外部设计参考

Cindy 的分层、section 组装、缓存前缀与改动门禁整理在
[`cindy-prompt-system.md`](cindy-prompt-system.md)。

## 4. 没有照搬的部分

- **不做多引擎 prompt parity**：jujin 目前同一 harness，local/cloud 只差入口与存储。
- **不做 host/engine 双层 prompt**：等出现第二个 harness 时再引入固定 host 段 +
  engine append。
- **不引入模板引擎**：只做 `{{name}}` 级占位符替换，不引入通用模板语法；动态变量
  由现有 Java 分支选择资源文件。
- **不让 handler 拼 prompt**：所有 JSON 系统提示词仍只从 `SystemPrompts` 出。

## 5. 修改提示词的检查清单

```text
[ ] 只改 SystemPrompts / ChatPrompt / 角色正文，不在 handler 里拼 prompt
[ ] 静态前缀仍逐字稳定；易变内容只在尾部
[ ] JSON 纪律块只出现一次
[ ] 字段名/上限未无意改变；与下游 parser 对齐
[ ] 资源文件路径存在且能被打包
[ ] 跑 ChatPromptTest、SystemPromptsTest、AnalystPromptsTest、PromptMessagesTest、
    ContextPromptsTest、ContextDigestTest、PromptBudgetTest、PromptSectionsTest
[ ] 说明是否影响缓存前缀与模型行为
[ ] 能用代码/工具保证的事，不写成 prompt 规则
```

## 6. 一句话

**学 Cindy 的“稳定层—上下文层—易变层”、有序 section 和唯一装配点；
固定正文、动态角色正文与用户消息模板都走 Markdown；上下文数据用同一个
`PromptSections` 拼装，只有变量/数据提取留在 Java。**
