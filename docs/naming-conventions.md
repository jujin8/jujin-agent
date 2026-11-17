# 命名约定

> 适用于会进入模型工具面、配置、账本、日志和 JSON 的标识。  
> Java 类型仍用 PascalCase，Java 常量仍用 UPPER_SNAKE。

## 工具名

统一使用 `lower_snake_case`；推荐写成“动词_对象”（如 `get_market_data`、`search_news`），但已存在的 `memory_read` / `run_result` 等稳定名字不为了词序重新改。**不加 `tool_` 前缀**，因为工具集合本身已经是命名空间。

```text
get_market_data
search_news
get_fund_flow
deepen_data
run_analyst
ask_analyst
read_memory
web_search
web_fetch
doc_search
deep_diagnosis
run_result
```

约束：

- 只允许小写字母、数字和下划线；
- 不能以数字开头；
- 不能有空段（`search__news`）、首尾下划线（`_search` / `search_`）；
- 最长 64 字符；
- 不能以 `tool_` 开头。

推荐动词（新工具优先采用）：

| 动词 | 用途 | 示例 |
|---|---|---|
| `get_` | 读取一个确定资源 | `get_market_data` |
| `search_` | 按条件检索 | `search_news` |
| `read_` | 读取已存储内容 | `read_memory` |
| `run_` | 启动一次重型分析/任务 | `run_analyst` |
| `ask_` | 向角色发起追问 | `ask_analyst` |
| `write_` | 写入/修改 | `write_memory` |

工具名是模型协议的一部分，改名必须同步提示词、工具账本和测试；不要在工具名里塞类型前缀。

## 角色 ID

角色 ID 同样使用 `lower_snake_case`，但必须带**分类前缀**：

```text
analyst_technical
analyst_fundamentals
analyst_sentiment
analyst_news
analyst_policy
analyst_lockup
analyst_hot_money
```

新的角色类别使用新的分类前缀，例如：

```text
analyst_sentiment
risk_aggressive
stage_catalyst
```

不要把角色写成驼峰：

```text
roleMarket          # 非法
analystFundamentals # 非法
market              # 非法：没有分类前缀
```

角色前缀表达“这是哪一类角色”，不是重复类型；工具名则依赖 `tools` 命名空间，不需要 `tool_`。

历史上的 `role_market` 等旧 ID 只在读取历史数据时由 `AnalystRole.canonical(...)` 归一，
不能用于新记录或新提示词。

## 角色目录

角色 ID、展示标签、职责说明、提示词入口和 AgentView 英文身份统一登记在
`RoleCatalog` 的 `RoleSpec` 中；对外展示用 `RoleView`，不要把内部字段直接暴露给前端。
提示词正文用 `{{identity}}` 占位，由 render 从 `RoleSpec.identity` 注入，不能另写一份身份句。

- 角色：`analyst_technical`、`manager`、`pm`、`risk_aggressive`、`risk_neutral`、`stage_catalyst` 等；
- `RoleSpec.markets` 声明可用市场，`RoleSpec.agentAccess` 声明 Agent PM 是否可咨询；
- DAG 阶段节点（`collect`、`quality_gate`、`completeness`）不是角色，标题继续来自图定义；
- 只读名册由 `RoleCatalog.analystRoster()` 通过组合提供 `AnalystRoster` 契约实现；
- 新增角色必须同时有 `RoleSpec`，并由目录校验；`role_*` 只用于读取历史数据。

## 注册校验

校验实现：

- 工具：`NamingRules.requireToolName(...)`，由 `ToolRegistry.register(...)` 调用；
- 角色：`NamingRules.requireRoleName(...)`，由 `RoleCatalog` 和动态分析师装配点调用。

非法名字在注册阶段直接失败，不允许进入工具列表或分析师清单。

示例错误：

```text
工具名必须是 lower_snake_case（小写字母/数字/下划线，不能有空段或尾随下划线）: searchNews
工具名不要加 tool_ 前缀（工具集合已是命名空间）: tool_search_news
角色 ID 必须带分类前缀（如 analyst_technical / analyst_fundamentals）: market
```

## 分层约定

| 层 | 规范 | 示例 |
|---|---|---|
| 工具名 | lower_snake_case | `search_news` |
| 角色 ID | lower_snake_case + 分类前缀 | `analyst_technical` |
| Java 类型 | PascalCase | `ResearchManager` |
| Java 常量 | UPPER_SNAKE | `ANALYST_TECHNICAL` |
| 展示文案 | 本地化中文 | “基本面分析师” |

工具和角色出现在同一事件流时，用字段区分类型，不要靠名字前缀：

```json
{"kind": "tool", "name": "search_news"}
{"kind": "role", "name": "analyst_technical"}
```
