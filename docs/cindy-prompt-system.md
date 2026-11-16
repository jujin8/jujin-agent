# Cindy 提示词系统设计：可复用观察

> 观察对象：`/Users/dzb/Projects/cindy`，快照 `fad7eb2b26`（2026-11-16）。
> 本文只记录**可迁移的设计**，不复制 Cindy 的产品文案。所有路径均以 Cindy 仓库为基准。

## 0. 先给结论

Cindy 的提示词系统不是“一个万能模板引擎”，而是：

```text
稳定前缀
  + 按固定顺序排列的 section
  + 少量引擎专属追加
  + 每轮放在尾部的动态内容
```

真正值得吸收的是以下五件事：

1. **动态片段有统一 section 组装函数**：固定前缀 + `name/order/text` 片段，排序、trim、空段过滤只做一次。
2. **稳定前缀是不可破坏的缓存契约**：易变内容只能进尾部；会话中途不增删/重排工具定义。
3. **共用正文与引擎专属正文分离**：产品规则只维护一份，只有真正不可移植的规则才放引擎层。
4. **提示词改动有 owner 门禁**：改 system prompt 前先确认，并评估缓存率、性能、内容准确性。
5. **能由代码保证的确定性不写进 prompt**：分支、校验、状态机、权限、重试都留在代码里。

不建议直接照搬的是多引擎 parity、通用模板语言和宿主/引擎双层结构——它们服务于 Cindy 的多 harness 形态，jujin 目前只有一个 harness，收益小于维护成本。

---

## 1. 事实来源

| 内容 | Cindy 中的位置 |
|---|---|
| section 数据结构与组装函数 | `packages/maker-core/src/agents/shared/system-prompt-sections.ts` |
| Claude Code 的 system prompt 拼接 | `packages/maker-core/src/agents/claude-code/index.ts` |
| Codex 的 developer instructions 拼接 | `packages/maker-core/src/agents/codex/index.ts` |
| Pi 的 append-system-prompt 拼接 | `packages/maker-core/src/agents/pi/index.ts` |
| Claude/Codex 引擎追加段 | `packages/maker-core/src/agents/{claude-code,codex}/system-prompt-append.{ts,md}` |
| Host 共用正文 | `apps/desktop/src/main/maker-host/host-system-prompt.md` |
| Host 运行时组装 | `apps/desktop/src/main/maker-host/runtimeConfigsCore.ts` |
| 插件静态提示词片段 | `apps/desktop/src/main/cindy-brain/staticPrompt.ts` |
| 缓存/性能/准确性约束 | `docs/dev-rules/maker-core-and-agent-behavior.md` §3–§4 |

---

## 2. 分层模型

Cindy 的提示词不是一整段字符串，而是按“生命周期和稳定性”分层：

| 层 | 典型内容 | 何时变化 | 稳定性 |
|---|---|---|---|
| Host 产品正文 | 身份、计划写法、提问带选项 | 随产品版本 | 高 |
| 引擎原生 preset | Claude Code / Codex / Pi 自带规则 | 随引擎版本 | 最高（不可见） |
| 引擎追加 | 仅某引擎需要的工具/协议差异 | 随引擎适配 | 高 |
| Bot/Profile | SOUL、任务画像、用户画像 | 随 Bot/会话 | 中 |
| Memory rules | 记忆写入/读取纪律 | 随能力开关 | 中 |
| Memory index | 当前工作目录 `MEMORY.md` 索引快照 | 会话启动时 | 会话内稳定 |
| 插件静态片段 | 插件声明的固定提示词 | 插件安装/更新 | 中 |
| 本次调用内容 | 当前问题、当前任务补充 | 每次调用 | 低（必须在尾部） |

关键点：**“稳定”不是按文件分，而是按生命周期分。** 同一个 Markdown 文件里如果混入时间戳，整个前缀都会失效。

---

## 3. 组装契约

### 3.1 动态片段的 section 组装函数

`assembleSystemPromptSections` 是**动态片段**（任务片段、插件片段）的统一组装函数；引擎主 system prompt 的固定段落顺序则由各引擎显式数组决定。它的核心抽象只有三个字段：

```ts
interface SystemPromptSection {
  name: string;
  order: number;
  text: string;
}
```

该函数的行为：

```text
fixedPrefix
  + sections 按 order、再按 name 排序
  + 每段 trim
  + 丢掉空段
  + 段间用空行连接
```

语义很窄，也很重要：

- `order` 决定稳定顺序；
- `name` 只做确定性 tie-break 和诊断；
- `trim` 和空段过滤只在这里做一次；
- 不提供条件表达式、循环、变量求值——这些由调用方用代码决定。

引擎主 system prompt 的固定顺序不交给通用排序，而是由 `claude-code/index.ts`、`codex/index.ts`、`pi/index.ts` 的显式数组定义——这也是可复用点：**固定层用显式顺序，动态层才用 section 组装**。

### 3.2 引擎差异只体现在“段的内容和位置”

Claude Code 的完整顺序大致是：

```text
SDK preset
→ Bot SOUL / delivery
→ maker engine append
→ memory rules
→ Ghost roster
→ profile marker
→ host system prompt
→ memory index
→ per-call user prompt
```

Codex 没有 SDK preset 段，其余段序与 Claude 对齐；Pi 保留自己的默认 prompt，只追加 host 段和用户段。

可复用的不是具体段名，而是：

```text
原生规则 → 产品共用规则 → 引擎差异 → 记忆 → 本次调用
```

越靠前越稳定，越靠后越易变。

### 3.3 动态内容必须在尾部

Cindy 明确禁止把以下内容放进稳定前缀：

- 时间戳、随机文案、易变计数器
- 每轮变化的账户/画像/记忆
- 会话中途增删或重排的 tool/MCP 定义

这些只能进 per-call user prompt 或尾部 section。原因是 Anthropic prompt cache 依赖**请求前缀逐字节稳定**，前缀一变，后面的缓存全部失效。

### 3.4 追加，不替换

引擎追加文件（如 `system-prompt-append.md`）的职责是**追加**，不是替换引擎原生 prompt：

- Claude：SDK `systemPrompt.append`
- Codex：`developerInstructions`
- Pi：`--append-system-prompt`

这样引擎自己调好的工具用法、工程约定和协议细节不会被产品层覆盖。

---

## 4. 值得吸收的设计

### 4.1 共用正文与引擎正文分离

Cindy 的规则：

- vendor-neutral 的产品规则 → host 层共用 Markdown
- 只在某引擎生效的规则 → 该引擎的追加文件
- 不为同一产品规则维护两份字节级重复的 `.md`

判断标准不是“这个文件属于谁”，而是：

> 这条规则是否**只对某个引擎成立**？只有成立才放引擎层。

### 4.2 提示词也是产品行为，需要 owner 门禁

Cindy 规定：

- 任何人不得擅自改 system prompt；
- 改动前必须和仓库维护者确认；
- PR 说明必须写“已确认”；
- 同时评估：缓存率、性能/返回速度、返回内容准确性；
- 静态检查发现不了行为漂移，必须用运行时实测数据。

这不是流程洁癖，而是因为 system prompt 一处改动会影响所有用户的所有会话。

### 4.3 代码优先，prompt 只做语言理解

Cindy 的硬规则：

```text
判断、分支、校验、状态机、数据结构转换、流程编排、
权限控制、错误处理、重试与兜底 → 代码
```

只有“需要语言理解/生成”的部分才交给 prompt。

反例：

- 用 prompt 判断“该不该调用某工具”；
- 用 prompt 校验 JSON 字段；
- 用 prompt 控制状态机跳转；
- 用 prompt 决定权限分支。

这些都应该由代码或 schema 保证。

### 4.4 插件静态片段也是 section

Cindy 的插件可以通过 `system-prompt` 控制点贡献静态片段：

```text
插件 manifest.systemPrompt[]
  → 按 agentKind 过滤
  → 转成 name/order/text
  → 统一 assembleSystemPromptSections
```

并且：

- 片段有总长度预算；
- 插件不可用时按 `onFailure` 决定 allow/block；
- 片段不是任意模板执行，只是静态文本 + 顺序。

这给“扩展能力但不把执行逻辑塞进 prompt”提供了一个可复用边界。

### 4.5 parity / snapshot 测试

Cindy 用：

- `runtimeConfigs.test.ts`
- `piRosterAssembly.test.ts`
- Headless `prompt-parity.test.ts`

锁定：

- 共用段是否真的进入每个引擎；
- 引擎差异段是否只在目标引擎出现；
- 同一份产品正文是否发生字节级漂移。

测试不是比较“措辞好不好”，而是比较**结构、顺序、来源和前缀稳定性**。

---

## 5. 不要混淆的几套“模板”

Cindy 里至少有四套不同的模板/文本机制：

| 机制 | 用途 | 是否有通用表达式 |
|---|---|---|
| `SystemPromptSection` | system prompt 分段组装 | 否，只排序/trim/join |
| 插件 `promptTemplate` | 插件 Agent 任务消息 | 否，严格 `{{user_message}}` / `{{event_json}}` 替换 |
| Scheduler 模板 | 自动化任务的 `{{param}}` | 否，表单参数替换 |
| OpenCLI `${{ ... }}` pipeline engine | 配方参数/URL/输出变换 | 是，但只用于 OpenCLI 配方 |
| Pi `--prompt-template` | Pi 加载 Markdown 提示词文件 | 否，由 Pi 自己处理 |

**不要把 OpenCLI 的表达式引擎误当成 LLM prompt 引擎。** 它解决的是“配方如何算出一个值”，不是“系统提示词如何分层”。

---

## 6. 映射到 jujin-agent

### 6.1 已经具备的部分

| Cindy 设计 | jujin 现状 |
|---|---|
| section 组装 | `PromptSections` / `PromptSection` |
| 固定前缀 + 动态尾部 | `ChatPrompt.CORE` + context/memories |
| 文本从代码中分离 | `PromptMarkdown` + `resources/prompts/*.md` |
| 唯一 JSON 装配点 | `SystemPrompts.system/user` |
| 结构/前缀测试 | `ChatPromptTest` / `SystemPromptsTest` / `PromptSectionsTest` |
| 代码优先 | AGENTS.md 已有约束 |
| 动态工具/上下文 | `ToolLedger` / `ContextDigest` / `ChatContext` |

### 6.2 可以吸收的增量

按成本从低到高：

#### A. Prompt inventory（最低成本）

新增一份提示词清单，记录：

```text
id
path
owner
kind: system / role / user / context / digest
cacheClass: static / session / per-turn
assemblyPoint
tests
```

收益：

- 改提示词时知道影响哪些装配点；
- 新加入者不需要 grep 整个仓库；
- 能机械检查“资源存在、装配点存在、测试存在”。

#### B. Prefix invariant test（低成本，高收益）

对每个 system prompt builder 断言：

```text
静态前缀逐字稳定
动态 section 只能出现在固定位置之后
同一输入重复构建得到同一字符串
```

jujin 已有部分断言；可以补一个统一测试，覆盖：

- `ChatPrompt`
- `SystemPrompts.system/user`
- `PmPrompt` / `PlanPrompt` / `TraderPrompt` / `ManagerPrompt`

#### C. Prompt change gate（流程收益）

把 Cindy 的门禁简化成 jujin 版：

```text
[ ] 改动是否触及 system prompt / 工具声明 / 上下文顺序？
[ ] 是否说明缓存前缀影响？
[ ] 是否跑结构测试和全量 verify？
[ ] 是否说明模型行为变化和回滚方式？
```

不是每个文案改动都要 owner 审批，但只要触及**稳定前缀**或**工具可见面**，就必须显式说明。

#### D. 插件/扩展片段（按需）

如果 jujin 未来允许第三方提供提示词片段，可以借用 Cindy 的模式：

```text
静态片段
+ name/order
+ 总长度预算
+ 失败策略
+ 统一 section 组装
```

但不要引入“插件可以执行任意提示词模板”的能力。

### 6.3 不建议直接吸收

- **多引擎 parity**：jujin 目前只有一套 harness，local/cloud 只差入口与存储；为不存在的第二引擎维护分层是空成本。
- **通用模板引擎**：section 已经足够；引入表达式语言会把提示词变成不可审查的程序。
- **宿主/引擎双层 Markdown**：等真的出现第二个 harness 再拆。
- **把动态工具定义放进稳定前缀**：会直接破坏缓存；这条只能反向吸收为禁止项。

---

## 7. 推荐的 jujin 吸收顺序

1. **先写 inventory**，不改运行时。
2. **补 prefix invariant 测试**，把现有 `ChatPrompt` / `SystemPrompts` 契约钉死。
3. **补变更检查清单**，把“缓存前缀/工具可见面”写进 AGENTS.md。
4. 如果出现第二个 harness，再讨论 shared host prompt + engine append。
5. 如果出现第三方提示词扩展，再讨论插件静态 section，不引入表达式引擎。

---

## 8. 一句话

Cindy 最值得吸收的不是它的某段文案，而是它的**边界**：

```text
稳定前缀只放稳定内容
动态内容只放尾部
共用规则只有一份
引擎差异只在必要时追加
能由代码保证的不写进 prompt
改 prompt 必须能说明缓存和行为影响
```

这六条与具体引擎无关，可以直接用于 jujin 的 `PromptSections` / `PromptMarkdown` / `SystemPrompts` 体系。
