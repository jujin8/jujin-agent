# 系统提示词组织设计

本文记录提示词的层次、装配边界，以及从 Cindy 借鉴/不借鉴的设计。原则是
**稳定前缀可缓存、动态内容在尾部、所有 JSON 系统提示词只走一个装配点**。

## 1. 当前结构

| 层 | 位置 | 稳定性 | 作用 |
|---|---|---|---|
| 对话静态正文 | `harness/prompt/ChatPrompt.CORE` | 最高 | 角色、回答/工具/记忆/边界纪律 |
| 对话动态上下文 | `ChatPrompt.build` | 每轮变化 | 今天、周末休市、账户、画像、长期记忆 |
| 评估输出纪律 | `assess/core/PromptRules.JSON_OUT` | 高 | 所有 JSON 回复的公共前缀 |
| 评估角色正文 | `AnalystPrompts` / `DiagnosisPrompts` / `DebatePrompts` / `ManagerPrompt` / `AgentPrompts` | 角色级 | 岗位职责与字段契约 |
| 字段上限 | `SystemPrompts.limits` | 角色级 | 输出长度硬约束 |

`ChatPrompt` 的静态正文必须逐字稳定，动态内容只能追加在尾部；`SystemPrompts.system`
把 `JSON_OUT` 放在角色正文之前，`SystemPrompts.user` 把纪律块放在用户消息之后。
这不是排版偏好，而是 exact-prefix 缓存的前提。

## 2. 从 Cindy 吸收的设计

Cindy 的 `SystemPromptSection {name, order, text}` + `assembleSystemPromptSections`
（stable / context / volatile）给了四个可迁移的点：

1. **固定前缀 + 有序片段**：先固定产品/输出纪律，再按稳定顺序拼任务上下文；
   易变内容排最后。jujin 已在 `ChatPrompt`（静态 CORE + 动态尾部）和
   `SystemPrompts`（纪律块在前）中采用这个不变量。
2. **核心装配点唯一**：角色正文不能各自拼输出纪律。jujin 用
   `SystemPrompts.system/user` 收口，新增提示词必须经过它。
3. **提示词一致性测试**：Cindy 用 parity test 比较 host 与 headless 的 prompt；
   jujin 用 `SystemPromptsTest`、`AnalystPromptsTest`、`ChatPromptTest` 锁定
   “纪律块在前/只出现一次/静态前缀稳定/上限存在”。
4. **变更门禁**：系统提示词影响所有会话与缓存，不是普通文案。改动必须说明
   (a) 行为影响、(b) 缓存前缀影响、(c) 跑了哪些 prompt 形状测试；能由代码
   保证的确定性规则不要塞进 prompt。

本次还新增了一个全局形状测试：所有会进入 JSON 系统提示词的 builder
（analyst / plan / trader / pm / manager / debate / agent / observer）都必须以
`PromptRules.JSON_OUT` 开头，且同一提示词里只出现一次。

## 3. 不直接照搬的部分

- **不引入多引擎 prompt parity**：jujin 目前是同一 harness，local/cloud 只是入口
  与存储不同，不需要为了“对齐”复制一套 prompt 文件。
- **不引入 `SystemPromptSection` 抽象本身**：当前只有 `SystemPrompts` 一个
  固定前缀 + body + caps 的装配点；没有多个动态 section 的真实消费者时，
  加一层抽象只会增加空壳。
- **不把 prompt 拆成运行时读取的 Markdown**：现有 Java text block 是编译期常量，
  没有资源加载、打包和启动失败路径；等确实需要非工程人员编辑时再迁移。
- **不照搬 Cindy 的 host/engine 双层**：jujin 没有 Claude/Codex/Pi 三引擎；
  等出现第二个 harness 时再引入固定 host 段 + engine append。

## 4. 修改提示词的检查清单

```text
[ ] 只改 SystemPrompts / ChatPrompt / 角色正文，不在 handler 里拼 prompt
[ ] 静态前缀仍逐字稳定；易变内容只在尾部
[ ] JSON 纪律块只出现一次
[ ] 字段名/上限未无意改变；与下游 parser 对齐
[ ] 跑 ChatPromptTest、SystemPromptsTest、AnalystPromptsTest、PromptBudgetTest
[ ] 说明是否影响缓存前缀与模型行为
[ ] 能用代码/工具保证的事，不写成 prompt 规则
```

## 5. 一句话

**学 Cindy 的“稳定层—上下文层—易变层”和唯一装配点，不学它当前不需要的抽象。**
