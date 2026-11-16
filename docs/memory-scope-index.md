# 记忆 scope 与索引注入（P1-2）

> 2026-11-16。目标：记忆条目有明确的归属（账户/组合/个股/会话）和来源时效；
> system prompt 只注入有界索引，正文按需 `memory_read`。**不引入向量库。**

## 1. 条目模型

`AgentMemoryStore.Entry` 在原有 6 个字段后新增：

```text
scope        account | portfolio | symbol | session（默认 account）
symbol       scope=symbol 时的标的代码（如 600519）
observedAt   数据观察时间（ISO-8601；不是写入时间）
expiresAt    过期时间（ISO-8601；空 = 不过期）
```

原有 `source` 仍然表示写入来源（`tool` / `turn-end` / `manual`）。
旧 JSON 没有这些字段时：`scope=account`、`symbol=""`、无时效，读取不失败。

### 为什么需要 symbol scope

- 「不碰 ST」是账户级长期约束；
- 「600519 跌破 1400 减仓」是标的级事实，不应该以同样权重注入所有股票对话；
- 同一句文字可以同时存在于账户与某只票下，去重/数字修正只在 **同 scope + 同 symbol**
  内发生，避免把 A 股票的止损纪律覆盖到 B 股票。

`memory_write` 支持：

```text
scope      account / portfolio / symbol / session
symbol     scope=symbol 时必填
ttl_days   1–3650；不传 = 不过期
```

回合末抽取器在正文**恰好包含一个 6 位代码**时自动写入 symbol scope；
包含多个代码时留在 account scope，避免张冠李戴。

## 2. 时效

- 过期条目不再参与 `search` / `rerank` / 注入 / 索引；
- `memory_read(id)` 仍可读取过期原文，并标注“已过期，不再自动注入”；
- 坏 `expiresAt` 按过期处理，不能把损坏数据变成永久有效；
- 过期条目不阻止同文重新写入（旧结论可以更新）。

## 3. 索引注入

产品装配默认：

```text
agent.memory.inject.index=true
```

`ChatBackground` 调用 `injectIndexForPrompt`，而不是全文 `injectForPrompt`：

- 索引最多 18 行、单行 80 字、总计 1600 字；
- 核心约束（preference/decision）优先，保留最早几条 + 最新修正；
- symbol 记忆显示为 `[个股 600519]`，让模型知道这是标的级结论；
- 近期 fact/note 只补几行；
- 截断时明确写“另有 N 条未列出，用 memory_search 查”；
- 正文用 `memory_read(id)` 取，工具结果不会自动反复塞回 system。

`injectForPrompt`（全文）保留给旧装配/测试/摘要场景；`agent.memory.inject.index=false`
可以回退到全文模式。两者都会过滤过期条目。

## 4. 工具变化

`memory` 能力现在有四个工具：

| 工具 | 用途 |
|---|---|
| `memory_search` | 可按 `scope`/`symbol` 过滤；返回摘要 + id + 来源/过期时间 |
| `memory_read` | 按 id 读完整正文、scope/symbol、来源、观察时间、过期时间 |
| `memory_write` | 写入 scope/symbol/ttl；写操作仍需审批 |
| `memory_forget` | 删除；写操作仍需审批 |

`memory_search(scope=symbol, symbol=600519)` 只返回该标的的 symbol 记忆；非法 scope
显式报错，不静默退化成全量。

## 5. 兼容性

- 本地 `memory.json` 与 cloud `cloud_memory` 的 JSON 都只是多几个可选字段，无需迁移版本；
- 旧条目默认账户级、无时效；
- `AgentMemoryPort` 新增方法都有默认实现，旧实现/测试桩不会被强制改；
- 账户目录、条数上限 300、单条 240 字、既有去重/数字修正逻辑保持不变。

## 6. 测试

- `AgentMemoryStoreTest.symbolScopeIsSeparateAndFilterable`：账户/个股隔离与按标的检索；
- `AgentMemoryStoreTest.expiredEntriesAreHidden...`：过期不检索/不注入，但可读审计；
- `AgentMemoryStoreTest.indexIsBoundedAndPointsToReadTool`：索引有界、含个股、截断明说；
- `MemoryAbilityTest.writeSymbolScopeAndReadByMemoryRead`：写入/搜索/读取闭环；
- `MemoryAbilityTest.symbolScopeRequiresSymbol...`：非法 scope/ttl/id 的负例；
- `MemoryExtractorTest.stockFactsAreWrittenToSymbolScope`：自动抽取单一代码归 symbol；
- `ChatBackgroundTest.indexMode...`：索引模式不塞完整正文；
- 既有全文注入/近义合并/数字修正测试全部保留。

全量：Agent **2087 passed / 0 failed / 3 skipped**；路由保持 **146**（本项不加路由）。

## 7. 非目标 / 已知边界

- 不引入向量库或 embedding；检索仍是字符二元组 + 现有 rerank；
- 不做跨账户/跨标的的语义消歧（只有“恰好一个 6 位代码”的保守推断）；
- symbol 记忆没有单独条数配额，仍共享账户 300 条上限；
- `portfolio`/`session` scope 已可写入和检索，但还没有专门的 UI/自动策略；
- 索引首屏只保证“有界”，不保证所有核心约束都出现；截断会明确显示剩余条数。
