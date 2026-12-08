# jujin-agent TUI 使用说明

> 当前版本：`0.1.12`。入口是 `bin/tui.sh`（Linux/macOS）/ `bin/tui.bat`（Windows），
> 实际启动的是 `jujin-local-cli` 的终端 TUI。

TUI 通过 HTTP 连接 agent，订阅同一条会话事件流；Web、TUI 和定时任务共用后端状态。

## 启动

```bash
# 默认连接 http://localhost:8080
bin/tui.sh

# 指定服务根地址、本地账户和初始会话
bin/tui.sh --base http://127.0.0.1:8080 --account local --session main

# 查看参数
bin/tui.sh --help
```

`--base` 是**服务根地址**，不要带 `/api`；客户端会自己拼 `/api/...`。

Unix 启动器使用 `jujin-local-cli` 的 shaded jar（不是 app jar —— app 刻意不依赖 CLI）。
部署版优先读 `<私有根>/bin/jujin-local-cli.jar`，开发态回落到
`jujin-local/local-cli/target/jujin-local-cli-*.jar`；缺失时执行
`bin/jujin-agent.sh build` 重新构建并部署。

也可以通过环境变量指定 API 地址（包含 `/api`）：

```bash
TUI_API_URL=http://127.0.0.1:8080/api bin/tui.sh
```

## 对话

直接输入内容并回车即可开始一轮：

- 正文按 Markdown 流式渲染；
- 工具调用会显示开始/结束和耗时；
- `Ctrl+C` 停止当前轮，并**暂停队列**；
- `/continue [sessionId]` 恢复暂停的队列，并重新订阅事件流；
- 一轮进行中继续输入，消息会排队；当前轮结束后自动接力显示，不需要重新发送。

### 补充当前轮

流式期间按 `Shift+Enter` 可以把输入作为补充注入当前轮（模型下一次思考时生效）。
终端不支持区分 Shift+Enter 时，使用：

```text
/steer 补充的内容
```

补充放不下时会转为排队，不会丢失。

### 审批与问题

- 需要审批的工具会暂停在 `AWAITING_USER`，TUI 会逐个询问允许/拒绝；
- 最后一个决策触发 resume 时，TUI 会先订阅事件流，继续显示恢复轮的工具进度和正文，不再只等最终文本；
- 审批通过后只执行被批准的原 tool call，不重发原问题；
- 模型提出的独立问题会在流结束后显示；支持选项编号、自由回答和 `/withdraw` 撤回；
- 回答独立问题默认只记录，不自动开启下一轮；继续对话请发送下一条消息。

## 命令

| 命令 | 说明 |
|---|---|
| `/quit`（`/exit`、`/q`） | 退出（也可 `Ctrl+D`） |
| `/clear` | 清屏（不切换或清空服务端会话） |
| `/sessions` | 列出会话；`*` 标记当前会话 |
| `/approvals [id]` | 查看待审批批次与工具明细 |
| `/approvals approve\|deny [callId\|all]` | 直接批准/拒绝；省略 callId 或写 `all` 处理全部 |
| `/approvals approve-all` | 一次批准全部待定调用 |
| `/approve [callId\|all]` | `/approvals approve` 的简写；无参数=全部 |
| `/deny [callId\|all]` | 拒绝当前批次全部或指定调用 |
| `/questions [id]` | 查看待答问题与选项 |
| `/questions answer <id> <内容>` | 直接回答；有选项时可填编号 |
| `/questions withdraw <id>` | 撤回待答问题 |
| `/use <id>` | 切换到已存在的会话 |
| `/new [id]` | 新建本地会话；下一条消息才会落盘 |
| `/help`（`/?`） | 命令列表 |
| `/brief` | 今日收盘简报（走对话和工具取数） |
| `/diag <代码> [light\|full\|agent]` | 诊断，默认 `light` |
| `/bt [策略] [起] [止]` | 回测并显示进度；默认 `momentum`、`2024-01-01` 到今天 |
| `/bt cancel <runId>` | 请求取消服务端仍在跑的回测 |
| `/stop` | 停止当前轮并暂停队列 |
| `/continue [sessionId]` | 恢复队列并重新订阅事件流（默认当前会话） |
| `/report [diagnosis\|backtest]` | 准确率报告，默认 `diagnosis` |
| `/backfill` | 回填到期决策（执行前确认） |
| `/calibrate [diagnosis\|backtest]` | 重新计算校准快照（只读） |
| `/export [diagnosis\|backtest]` | 导出准确率报告 Markdown |
| `/audit [origin] [status] [limit] [offset]` | 命令审计，可按来源/状态筛选并翻页 |
| `/model` | LLM 用量与缓存命中 |
| `/setup` | 首启向导：填网关/模型/key，测试通过后保存到当前账户（key 掩码输入、不回显） |
| `/data-backfill [start\|stop]` | 市场数据回填进度/开始/暂停（与 `/backfill` 的决策回填不同） |
| `/data` | 渠道限流与压力 |
| `/status [sessionId]` | 会话状态（默认当前会话） |
| `/history [sessionId]` | 对话历史、turnId 与最近回退点（默认当前会话） |
| `/run <runId>` | 查看长任务状态、当前步骤和摘要 |
| `/run-cancel <runId>` | 取消长任务 |
| `/watch` | 事件盯盘快照：待复核、今日次数、最近事件与复核 |
| `/rewind <turnId> [原因]` | 回退对话上下文；执行前必须确认（不撤销工具副作用） |
| `/sched` | 定时任务列表 |
| `/sched resume <id>` | 恢复被暂停/自动停用的定时任务 |
| `/sched pause <id>` | 暂停定时任务（不再按 cron 触发） |
| `/sched run <id>` | 手动运行一次定时任务 |
| `/sched runs <id>` | 查看定时任务最近运行历史 |

### 事件渲染

对话事件流中的这些事件会直接出现在 TUI：

- `diagnosis_node`：深度诊断的节点进度；
- `turn_bill`：本轮 token 与费用；
- `context_digest`：跨轮摘要更新（失败时明确标注保留旧摘要）；
- `tool_freshness_alert`：过期工具证据；
- `grounding_warn` / `action_warn`：数字/动作接地告警；
- `watch_event` / `watch_review`：盯盘事件与复核结果。

长正文不会整段刷屏：`turn_bill`、摘要和告警只显示元信息与摘要。

### `/run` 与 `/watch`

```bash
/run r_xxxxxxxx
/run-cancel r_xxxxxxxx
/watch
```

`/run` 查询 `GET /api/runs/{id}`，显示状态、当前步骤、已完成步数、耗时和摘要；
完整正文不在 TUI 一次打印，需要在对话里用 `run_result` 工具按 offset 分页取。
`/run-cancel` 对已结束任务会明确显示“未取消”，而不是把它当成异常。
`/watch` 查询 `GET /api/watch`，事件是线索不是结论，正文压成一行摘要。

### `/diag`

```bash
/diag 600519              # light：日常快扫
/diag 600519 light
/diag 600519 full         # 含完整辩论，通常数分钟
/diag 600519 agent        # 由 PM 自主选择询问哪些分析师（CN）
```

旧的中间档位已经移除；未知档位按 `light` 处理，避免自由文本进入缓存指纹。

诊断结论同时显示原始置信度和校准置信度：

```text
结论：BUY（置信度 64% 校准，原始 70%，样本 24） 建议仓位 5%
结论：HOLD（置信度 60%，未校准，样本 7） 建议仓位 0%
```

HOLD 不参与方向性校准；历史样本少于 10 条时也不校准。

### 长命令安全与翻页

- `/backfill` 会先打印影响范围并要求 `y`/`yes` 确认，取消时不发请求；
- `/diag` 的 SSE 请求会检查 HTTP 状态；非 2xx 时显示状态码和响应体，不会静默显示空树；
- `/audit` 支持 `limit` / `offset`，例如 `/audit TUI OK 20 40`；结果底部会给出下一页 offset；
- `/sched runs <id>` 查看定时任务运行历史。

### 回测取消

```bash
/bt momentum 2024-01-01 2025-01-01
/bt cancel btxxxxxxxx
```

服务端取消是**协作式**的：设置取消信号，回测在下一个交易日边界停下，已跑完的当日
不再继续；状态显示 `CANCELLED`，结果不采用。`/bt cancel` 可在另一个 TUI/终端执行。
已结束的 run 返回 409，不会假装取消成功。

### `/history` 与 `/rewind`

```bash
/history
/history chat-1
/rewind t_xxxxxxxx  重新从这里提问
```

`/history` 按 `turnId` 分组显示最近的可见消息，turnId 完整展示，可直接复制给
`/rewind`。最近一次回退的目标 turn 会标为 `↩ 回退点`，底部显示隐藏轮数、消息数和
回退时间；没有回退标记时也会明确说明。

```text
历史 · 会话 main
  状态 IDLE · 更新 11-17 10:14
  turn t_3f87abb0-72f8-44ce-86b3-f2d5e4c5842f  ↩ 回退点
    你  请只回复：甲
    助手  甲
↩ 最近回退点 t_3f87abb0-... · 隐藏 1 轮 / 2 条 · 11-17 10:14
```

`/rewind` 在发请求前先打印目标、原因和副作用警告，并要求输入 `y`/`yes` 确认；
直接回车或其它输入一律取消，不会修改会话。确认后也只追加 `message_rewind` 标记并
截断之后的对话上下文；报告、记忆、自选、账本、账单和已执行工具副作用**不会撤销**。
服务端仍会检查运行中、待审批、待答问题、队列和插话；存在这些状态时返回 409，
不会静默半截回退。

### 启动时的待处理项

启动后会检查当前会话的待审批和待答问题；有内容时只打印摘要，不阻塞输入：

```text
⏸ 有 1 个待审批工具 —— /approvals 查看
❓ 有 2 个待答问题 —— /questions 查看
```

详情使用 `/approvals`、`/questions`；也可以显式指定其他会话 id。

查看后可以直接处理，不必等到下一次对话流结束：

```text
/approvals approve c1
/approvals approve
/approvals approve-all
/approve
/approve c1
/approvals deny c1
/questions answer q1 2
/questions answer q1 我的补充说明
/questions withdraw q1
```

### 会话生命周期

```bash
bin/tui.sh --session main    # 启动时选择会话
/sessions                   # 查看当前账户的会话
/use chat-1                 # 切换
/new                        # 生成新的本地会话 id
/new my-session             # 指定新会话 id
```

`/new` 只切换客户端的当前会话，不会先创建服务端空记录；发送第一条消息后才会落盘。
`/clear` 仍然只是清屏，不会归档或清空服务端历史。

### `/continue` 与队列恢复

```bash
/continue
/continue chat-1
```

`/continue` 不只解除 `/stop` 造成的暂停：它会读取 `/status` 的 `lastSeq`，从继续之前的
事件游标之后重新订阅 SSE。因此重启恢复的队列、以及 Web/其他 TUI 排入的队列，都会
在 TUI 里继续显示用户消息、工具进度和最终回答。

队列跑空后自动停止订阅；暂停中或没有排队/运行任务时不会建立空订阅。订阅期间
`Ctrl+C` 会停止当前轮并暂停队列，和普通对话一致。

### `/status`

显示当前会话的：

- `turnState` / 是否运行 / 是否 live
- 待审批和待答问题
- 队列、执行中、插话数量
- 队列是否暂停/已满
- 是否还能接收新输入及 admission 模式

有待处理项时，状态面板底部会直接给出可执行命令：

```text
  → /approvals 查看并直接决策
  → /questions 查看并回答
  → /continue 恢复并订阅
  → /stop 停止当前轮
```

输入命令时按 `Tab` 可补全命令和常用子命令（`/diag` 的档位、`/sched` 的
`resume|pause|run|runs`、`/approvals` 的决策词等）。补全不访问网络，离线也不会卡输入。

### `/sched`

```bash
/sched
/sched resume sch-xxxxxxxx
```

列表包含任务 `id`、cron、下次触发、上次结果，以及 `［已暂停］`/`［自动停用］` 标记。
连续失败会自动停用任务；恢复必须显式执行 `/sched resume <id>`。
`/sched pause <id>` 只暂停触发，不删除任务与历史；`/sched run <id>` 立即手动运行一次，
结果写入 `/sched runs <id>`。手动运行有单任务互斥，重复提交返回“已在运行”。
`/sched runs <id>` 显示最近运行时间、成功/失败和结果摘要。

## 环境变量

| 变量 | 默认值 | 说明 |
|---|---|---|
| `TUI_API_URL` | `http://localhost:8080/api` | 后端 API 地址（包含 `/api`）；`--base` 优先 |
| `JAVA_HOME` | 系统 Java | 需要 JDK 25+ |
| `NO_COLOR` | 未设置 | 设置后关闭 ANSI 颜色 |
| `TERM` | 系统终端 | `dumb` 时关闭颜色和原地刷新 |

## 说明

- TUI 只做 HTTP 客户端，不直接访问数据库或模型；
- 断线重连依靠事件流 `seq` 续传；
- 事件流会回放历史，TUI 按本次 `turnId` 过滤，不会把上一轮事件混入本轮；
- 旧版非交互 CLI 已经退场，行情/回测/报告请通过 TUI 对话工具或 Web 使用。
