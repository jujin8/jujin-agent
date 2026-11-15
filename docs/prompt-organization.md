# 系统提示词组织设计

本文记录提示词的层次、装配边界，以及从 Cindy 借鉴后实际落地的部分。原则是
**稳定前缀可缓存、动态内容在尾部、固定文本与装配逻辑分离**。

## 1. 当前结构

| 层 | 位置 | 稳定性 | 作用 |
|---|---|---|---|
| 对话静态正文 | `prompts/chat-core.md` → `ChatPrompt.CORE` | 最高 | 角色、回答/工具/记忆/边界纪律 |
| 对话动态上下文 | `ChatPrompt.build` | 每轮变化 | 今天、周末休市、账户、画像、长期记忆 |
| 评估输出纪律 | `prompts/output-rules.md` → `PromptRules.JSON_OUT` | 高 | 所有 JSON 回复的公共前缀 |
| 评估角色正文 | `prompts/*.md` → `AnalystPrompts` / `DiagnosisPrompts` / `DebatePrompts` / `ManagerPrompt` / `AgentPrompts` | 角色级 | 岗位职责与字段契约 |
| 片段装配 | `runtime.prompt.PromptSection/PromptSections` | — | 固定前缀 + 按 order 排序的片段 |
| Markdown 读取 | `runtime.prompt.PromptMarkdown` | — | classpath 资源读取、换行归一化、缺失 fail-fast |

`ChatPrompt.CORE` 从 `prompts/chat-core.md` 读取，静态正文必须逐字稳定；动态内容只能
追加在尾部。`SystemPrompts.system` 把 `PromptRules.JSON_OUT` 作为第一个 section，
`SystemPrompts.user` 把纪律块放在用户消息之后。所有 JSON 系统提示词的角色正文也从
`prompts/*.md` 读取；这些顺序由 `PromptSections` 统一处理，不是排版偏好，而是
exact-prefix 缓存的前提。

## 2. 从 Cindy 吸收并落地的设计

Cindy 的 `SystemPromptSection {name, order, text}` + `assembleSystemPromptSections`
（stable / context / volatile）给了四个可迁移点：

1. **固定前缀 + 有序片段**：jujin 新增 `PromptSection` / `PromptSections`，
   `ChatPrompt` 用 `CORE` + context/memories sections，`SystemPrompts` 用
   rules/body/caps sections；名字与 order 显式，动态段仍排在稳定段之后。
2. **固定文本从代码中分离**：`PromptMarkdown` 从 classpath 读取
   `prompts/chat-core.md`、`prompts/output-rules.md`、`prompts/manager.md`；
   缺失资源直接失败，不静默变成空提示词。
3. **唯一装配点**：`SystemPrompts.system/user` 仍负责所有 JSON 系统提示词的
   rules/body/caps 顺序；角色正文不能各自拼纪律块。
4. **形状/前缀测试**：`SystemPromptsTest` 覆盖全部系统提示词 builder，
   `ChatPromptTest` 锁静态前缀，`PromptSectionsTest` 锁排序/trim/空段，
   `AnalystPromptsTest` 锁角色与纪律块。

## 3. 迁移边界

已迁移到运行时 Markdown 的角色正文：

```text
harness:  chat-core.md
assess:   output-rules.md, manager.md
assess:   analyst-*.md
assess:   diagnosis-plan.md, diagnosis-trader-cn.md, diagnosis-trader-global.md, diagnosis-pm.md
assess:   debate-*.md, agent-pm-system.md
```

动态变量通过 `{{name}}` 占位符传入 `PromptMarkdown.load(..., Map)`；未替换的占位符
直接失败。仍留在 Java 的是**用户消息正文**（追问、复盘、简报）以及 `PmPrompt` 的
上下文分段计量：它们主要做运行时数据拼装，不是固定系统角色正文。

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
[ ] 跑 ChatPromptTest、SystemPromptsTest、AnalystPromptsTest、PromptBudgetTest、PromptSectionsTest
[ ] 说明是否影响缓存前缀与模型行为
[ ] 能用代码/工具保证的事，不写成 prompt 规则
```

## 6. 一句话

**学 Cindy 的“稳定层—上下文层—易变层”、有序 section 和唯一装配点；
固定正文与动态角色正文都走 Markdown，只保留用户消息/上下文拼装为 Java。**
