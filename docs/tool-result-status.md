# 工具结果状态矩阵（ToolStatus）

> 契约：`Tool.invoke(args) -> ToolResult(status, text, succeeded, failed, detail)`。
> 文本仍是给模型看的自然语言；状态只给循环、遥测和守卫用。
> 纯文本工具默认 `OK`；有失败/部分成功语义的工具在 `invoke` 里显式返回状态。

## 状态语义

| 状态 | 含义 | 典型场景 |
|---|---|---|
| `OK` | 操作完成，或目标状态已经成立（幂等） | 保存成功；`memory_write` 发现已存在；查询成功但结果为空 |
| `PARTIAL` | 执行了，但只有部分子操作成功 | `refresh_data` 2 成功 / 1 失败；`holding_review` 某只诊断失败 |
| `FAILED` | 动作没完成 | 缺参数、id 不存在、字段非法、写盘失败、数据源不可用 |
| `NEEDS_APPROVAL` | 被审批闸拦下，等确认；**没有执行** | 循环设置，工具不返回 |
| `DENIED` | 被策略拒绝；**没有执行** | 循环设置，工具不返回 |

三条容易错的边界：

- **空结果不是失败**：搜索不到、列表为空、没有持仓 → `OK` + 文本说明；
- **幂等不是失败**：重复写入、已在自选、目标状态已成立 → `OK` + detail；
- **审批不是失败**：`NEEDS_APPROVAL/DENIED` 没有执行，不能计入 `FAILED`。

## 矩阵

图例：✅ = 已迁；⏳ = 待迁；· = 默认 OK 足够（只读）。

### 记忆 / 自选 / 画像 / 定时 / 报告 / 长任务

| 工具 | 类型 | 状态 | 规则 |
|---|---|---|---|
| `memory_write` | 写 | ✅ | 空白正文 `FAILED`；新写入/已存在 `OK`（已存在是幂等） |
| `memory_forget` | 写 | ✅ | 缺 id / 未找到 `FAILED`；删除成功 `OK` |
| `add_to_watchlist` | 写（多 code） | ✅/⏳ | 空 codes `FAILED`；非空成功 `OK`；**逐 code 部分成功留 Phase 2b** |
| `remove_from_watchlist` | 写（多 code） | ✅/⏳ | 同上 |
| `setup_profile` | 写 | ✅ | 字段非法 / 无可写字段 `FAILED`；更新成功 `OK`（部分字段更新是正常语义，不是 PARTIAL） |
| `schedule_create` | 写 | ✅ | 缺参 / cron 解析失败 / 创建失败 `FAILED`；成功 `OK` |
| `schedule_cancel` | 写 | ✅ | 缺 id / 不存在 `FAILED`；取消成功 `OK` |
| `save_report` | 写 | ✅ | `IOException` `FAILED`；存档成功 `OK` |
| `write_report` | 生成（不落盘） | · | 默认 `OK`；异常由循环置 `FAILED` |
| `cancel_task` | 写（HITL） | ✅ | 缺参 / 格式错 / 任务不存在 / 取消失败 `FAILED`；成功 `OK`；回测与 full 深挖共用 |

### 批量 / 多子操作（Phase 2b）

| 工具 | 状态 | 规则 |
|---|---|---|
| `refresh_data` | ✅ | 按 code 循环：全成功 `OK`，部分 `PARTIAL(succeeded,failed)`，全失败 `FAILED`；非 quote / 未接入类别 `FAILED` |
| `holding_review` | ✅ | 逐票诊断：inputs 数 / 失败数 → `OK/PARTIAL/FAILED`；无持仓 `OK` |
| `recompute_factors` | ✅ | ready / skipped 因子数 → `OK/PARTIAL/FAILED`；已有任务在跑 `FAILED` |
| `add/remove_to_watchlist` | ✅ | CN 6 位代码逐项校验；无效代码计入 failed；部分成功 `PARTIAL`；移除“未在自选”是 no-op OK |
| `deep_diagnosis` | ✅ | light：覆盖完整 `OK`，覆盖不足/部分 code 失败 `PARTIAL`，全部降级/失败 `FAILED`；full/agent：提交成功 `OK` + runId，缺 run 服务 / agent 多只 / agent 未装配 / 非 local `FAILED`；agent 不写诊断历史 |

### 行情历史 / 财报 / 组合 / 预警 / 回测取消（P0 工具）

| 工具 | 类型 | 状态 | 规则 |
|---|---|---|---|
| `get_price_history` | 只读 | ✅ | 有 K 线 `OK`；指数走本地指数命名空间，成交额列显示 `-`（指数 K 线源无真实成交额）；最新日K与同日实时快照冲突时，用 `get_quotes` 快照覆盖展示原值并标注；输出近 5/20/60 交易日收盘收益、区间最高价/最高收盘、盘中/收盘最大回撤和当前回撤；区间无数据/停牌 `OK` + 明确说明 + 已有最新日期；代码/日期/period/adjust 非法、limit<1 `FAILED`；limit>500 截断并在文本说明 |
| `get_fundamentals` | 只读 | ✅ | 有财报 `OK`；无数据 `OK` + 明确说明；代码/日期/quarters 非法 `FAILED`；quarters>16 截断并说明；0 值必须标注“可能未披露” |
| `list_holdings` | 只读 | ✅ | 空仓/有仓都 `OK`；行情取不到的持仓按成本价估算并在文本标注；组合端口缺失/读取失败 `FAILED` |
| `record_trade` | 写（HITL） | ✅ | 成交 `OK`；现金不足/持仓不足（禁卖空）/缺行情且未给价/参数非法 `FAILED`，失败不落盘；输出必须写明“虚拟组合，不接券商” |
| `list_alerts` | 只读 | ✅ | 空列表 `OK` + 明确说明；预警服务缺失 `FAILED` |
| `create_price_alert` | 写（HITL） | ✅ | 创建/已存在相同预警 `OK`（幂等，不重复写）；target≤0 / direction 非法 / 代码非法 `FAILED` |
| `cancel_price_alert` | 写（HITL） | ✅ | 按代码删除该账户全部预警，成功 `OK` + 条数；没有该代码预警 `FAILED`（不静默成功） |

### 大盘 / 板块 / 报告读取 / 数据校验 / 定时暂停（P1 工具）

| 工具 | 类型 | 状态 | 规则 |
|---|---|---|---|
| `get_market_overview` | 只读 | ✅ | 有指数 K 线 `OK`；单个指数缺失在文本明确标注（不用 0 代替）；全部缺失/日期早于数据 `FAILED`；limit>20 截断并说明；指数 K 线源无真实成交额，不展示成交额（成交额用 get_daily_briefing/get_quotes） |
| `read_report` | 只读 | ✅ | 不传 reportId 列出报告（空列表 `OK` 明确；limit>50 截断）；传 reportId 时正文缺失 `FAILED`；正文过长截断并标注；maxChars>30000 截断说明；按账户隔离 |
| `data_quality_check` | 只读 | ✅ | 校验执行成功即 `OK`（违规是数据结论，写在每条规则里）；执行异常 `FAILED`；只读 quote/reference |
| `schedule_set_enabled` | 写（HITL） | ✅ | 暂停/恢复成功 `OK`；缺 id/enabled、任务不存在、暂停失败或 cron 无法排期 `FAILED` |
| `schedule_run` | 写（HITL，HEAVY） | ✅ | 缺 id/任务不存在/已在手动运行/调度未装配 `FAILED`；提交成功 `OK`（异步，不改变 cron 下次触发） |

### 批量报价 / 交易日历 / 模型健康（P2 工具）

| 工具 | 类型 | 状态 | 规则 |
|---|---|---|---|
| `get_quotes` | 只读 | ✅ | 单只：取不到行情 `FAILED`；批量/自选：有报价 `OK`；输出当前快照的 PE(TTM)/静态PE/TTM EPS/PB/总市值，不把估值日值当实时；部分缺失在文本列明（不用 0 代替）；空自选/空 codes `OK` 明确说明；整批取不到或限流/网络异常 `FAILED`；无效代码在取数前拒绝；超过 50 截断并说明 |
| `get_market_status` | 只读 | ✅ | 按本地交易日历输出是否交易日/上一/下一交易日；market 非法或日期格式错 `FAILED`；不判断盘中开闭市、不联网 |
| `get_model_health` | 只读 | ✅ | 只读 60s 缓存：有缓存 `OK` + status/latency/detail；无缓存 `OK` + UNKNOWN（未探测），不主动联网；不输出密钥 |

### 本地工具（盯盘 / 数据回填）

| 工具 | 类型 | 状态 | 规则 |
|---|---|---|---|
| `get_watch_status` | 只读 | ✅ | 快照读取成功即 `OK`（无事件也 `OK` + 明确说明）；服务未装配/读取异常 `FAILED`；事件文本标为“线索不是结论” |
| `get_data_backfill` | 只读 | ✅ | 进度读取成功即 `OK`（未开始也 `OK`）；读取异常 `FAILED` |
| `control_data_backfill` | 写（HITL） | ✅ | `start` 已运行是幂等 `OK`（不重复启动）；启动异常/参数非法 `FAILED`；`stop` 未运行是 `OK`（无事可做），请求暂停成功 `OK`；不把“已请求暂停”说成“已完成” |

### 本地运行观测

| 工具 | 类型 | 状态 | 规则 |
|---|---|---|---|
| `get_channel_pressure` | 只读 | ✅ | 有观测 `OK`；无请求记录 `OK` + 明确说明；计数读取异常 `FAILED`；403 与 429 分开 |
| `get_model_usage` | 只读 | ✅ | 有调用 `OK`；无调用 `OK` + 明确说明；缓存未上报显示“未上报”而不是 0%；读取异常 `FAILED` |
| `get_command_audit` | 只读 | ✅ | 有/无匹配记录都 `OK`；非法 origin/status `FAILED`；按当前账户隔离，limit 上限 50 |

### 只读 / 搜索（Phase 2c）

| 工具 | 状态 | 规则 |
|---|---|---|
| `get_quotes`（单只） | ✅ | 取不到行情（代码不存在/源不可用）`FAILED` |
| `search_news` / `search_stock` | ✅ | 0 结果 `OK`；源异常由循环 `FAILED` |
| `web_search` | ✅ | 0 结果 `OK`；provider 鉴权/限流/超时 `FAILED`；未配置时新闻源成功 `OK`，兜底也失败 `FAILED` |
| `web_fetch` | ✅ | 成功 `OK`；SSRF 拒绝 / 空正文 / 超时 / 鉴权 / 限流 / 未配置 `FAILED` |
| `doc_search` | ✅ | 0 命中 `OK`；索引读失败 / 未配置 `FAILED` |
| `read_document` | ✅ | 不传 name 列出投喂箱 `OK`；传 name 成功 `OK`；文件名非法 / 格式不支持 / IO 失败 `FAILED` |
| `get_daily_briefing` | ✅ | 有“本节跳过/取不到” → `PARTIAL`；完整 `OK` |
| `data_sources` | ✅ | 过滤后为空 `OK`（空结果不是失败）；非法 topic/market `FAILED`；整个台账读不到/DataFeed 未注入 `FAILED`（单个源元数据坏只降级该项，不失败） |
| `get_profile` / `list_watchlist` / `schedule_list` / `memory_search` / `memory_read` / `data_status` / `list_strategies`（含回测能力边界） / `get_task_status` / `get_task_result` / `get_diagnosis_timing` / `get_track_record` / `portfolio_risk` | 默认 | 查询成功即 `OK`（空结果也 `OK`）；源异常由循环 `FAILED`；`get_track_record(includePending=true)` 只追加待回填清单，不触发回填 |
| `run_backtest` | ⏳ | 提交与完成是否分开待定；至少不能把“已提交”说成“已完成” |

## 迁移与守卫顺序

1. **Phase 2a（当前）**：上面 9 个副作用单操作工具；
2. **Phase 2b**：批量/多子操作返回 `PARTIAL` + 真实计数；
3. **Phase 2c**：只读/搜索的“源不可用”标 `FAILED`，空结果保持 `OK`；
4. **Phase 2d**：`deep_diagnosis` 覆盖不足 / 部分失败 → `PARTIAL`，全部降级/失败 → `FAILED`；
5. **Phase 3**：`ActionGrounding` 按工具消费 `toolRuns/status`。
   **未迁完的工具不能直接信 status** —— 默认 `OK` 会把语义失败显示成成功；
   迁移期间保留文本兜底，按工具逐个切换。

## 新增工具检查清单

- [ ] 有失败分支 → 在 `invoke` 里返回 `FAILED`（不要默认 `OK`）；
- [ ] 多子操作 → 返回 `PARTIAL` + `succeeded/failed`；
- [ ] 空结果 / 幂等 → `OK` + detail，不要标失败；
- [ ] 不返回 `NEEDS_APPROVAL/DENIED`（由循环设置）；
- [ ] 文本保持人类可读，状态不替代文本。


## 消费方（Phase 3）

`AgentLoop` 产出 `Outcome.toolRuns`（每次调用一条 `ToolRun`），`TurnExecution` 把它交给
`ActionGrounding`。判断规则：

| status | 算动作成功 | 算失败声明证据 |
|---|---|---|
| `OK` | ✅ | — |
| `PARTIAL` | —（有失败子操作） | ✅（支持"部分失败"） |
| `FAILED` | — | ✅ |
| `NEEDS_APPROVAL` / `DENIED` | — | — |

`STRUCTURED_TOOLS`（Phase 2a/2b/2c/2d 与 P0/P1/P2 新增，共 38 个工具）只看 status，不再从文本猜
"没有/未/失败"；未迁工具仍用工具结果文本兜底。旧的
`check(answer, transcript, int toolFailures)` 入口已删除，调用方必须传 `toolRuns`；
`toolFailures` 仍只作 UI/旧计数，不用于新判断。


## 回答侧：非动作的工具结果声明

`ActionGrounding` 不只校验“已加入自选”这类动作，也校验模型复述的工具输出：

| 声明 | 需要的工具证据 |
|---|---|
| `未知/非法的股票代码`、`未取到 … 行情` | `get_quotes` / `search_stock` / `refresh_data` 结果里有未知/非法/未取到/失败 |
| `抓取被拒绝`、`只允许公网`、`内网拒绝` | `web_fetch` / `web_search` 结果里有拒绝/只允许公网/内网 |
| `抓取失败（网络/超时）`、`正文为空`、`抓取通道未就绪` | 结果里有抓取失败/超时/网络/正文为空/未就绪（不能拿拒绝顶替） |
| `抓取成功`、`已抓取到`、`正文可疑` | `web_fetch` 结果里有成功页面标记 `[E#]` / 字符数 / 正文可疑 |
| `检索失败`、`未配置搜索 API`、`没有命中结果`、`外部搜索未配置` | `web_search` / `doc_search` / `search_news` 对应结果 |
| `来源：外部搜索`、`共 N 条`、`搜到 N 条`、`改用财经新闻源/Bing` | `web_search` / `doc_search` / `search_news` 结果里有来源/条数/降级标记 |
| `未知的记忆 id`、`没有找到 id 为 …`、`没有找到该记忆` | `memory_forget` / `memory_search` 对应结果 |
| `已保存/写入长期记忆`、`记忆已保存` | `memory_write` 结果里的 `已记住` / `id m-…` / “已经存在” |
| `匹配 N 条记忆`、`找到 N 条记忆`、`没有匹配…记忆`、`没有任何长期记忆` | `memory_search` 对应结果 |
| `没有这个任务`、`任务不存在`、`未知的任务 id`、`没有找到该任务` | `schedule_cancel` / `schedule_list` 对应结果 |
| `已创建：…（id=sch-…）`、`下次触发`、`cron 无法解析`、`没有创建任何任务` | `schedule_create` 对应结果 |
| `格式暂不支持`、`无法读取`、`读取失败`、`没有这个文件` | `read_document` 对应结果 |
| `在本地语料中找到 N 条`、`本地语料为空`、`没有命中` | `doc_search` 对应结果 |
| `报告已存档`、`文件已写入`、`Markdown/HTML` | `save_report` 对应结果 |
| `已读取文件`、`读取成功`、`文件内容如下` | `read_document` 对应结果 |
| `存档失败`、`保存失败`、`文件写入失败` | `save_report` 对应结果 |
| `刷新失败`、`重算失败` | `refresh_data` / `recompute_factors` 对应结果 |
| `现价`、`涨跌幅`、`成交额`、`PE/PB` | `get_quotes` / `get_daily_briefing` 对应结果 |
| `匹配结果：`、`没有匹配…的股票` | `search_stock` |
| `近期相关新闻`、`暂无相关新闻` | `search_news` |
| `自选 N 只`、`自选是空的` | `list_watchlist` |
| `投资画像（账户：`、`未设置投资画像` | `get_profile` |
| `数据覆盖度：` | `data_status(view=coverage)` |
| `任务状态：`、`还没有任何任务运行记录` | `data_status(view=refresh)` |
| `可用策略 N 个`、`未发现任何策略插件` | `list_strategies` |
| `回测能力边界：` | `list_strategies`（附在策略列表后） |
| `回测已提交`、`回测未提交：`、`未知策略：` | `run_backtest` |
| `找不到任务`、`回测完成：`、`回测失败：` | `get_task_status` |
| `组合风险（账户：`、`没有持仓，组合风险无从谈起` | `portfolio_risk` |
| `持仓体检（账户：`、`没有持仓，无需体检`、`体检了 N 只` | `holding_review` |
| `每日股票简报`、`收盘复盘`、`【大盘】`、`本节跳过` | `get_daily_briefing` |
| `报告已生成（未存档）`、`reportId：` | `write_report` |
| `最近一次诊断：`、`还没有节点归因记录` | `get_diagnosis_timing` |
| `已结算决策：`、`还没有可复盘的数据` | `get_track_record` |
| `run …（`、`没有这个 run`、`找不到任务` | `get_task_status` |
| `投喂箱里有 N 个文件`、`投喂箱是空的` | `read_document`（不传 name） |

> 仓库当前**没有** todo 管理或 shell/命令执行工具：`已创建待办/待办已完成`、
> `命令执行成功/失败`、`命令输出`、`退出码` 这类声明没有可对应工具，直接提示
> “当前没有可执行该操作的工具 / 本轮没有对应工具结果”。不伪造成不存在的工具名。
| `工具返回原文：` / `调用结果：` | 本轮至少有一次工具调用；否则直接告警 |

普通解释、条件句（“如果…会返回…”）、否定/拒绝转述不算声明；证据只取本轮
`ToolRun` 对应的工具消息；没有逐条状态的未迁工具才走 transcript 文本兜底。

> 仓库没有名为 `write_file` / `read_file` 的工具：实际写盘是 `save_report`，
> 读投喂箱文件是 `read_document`；这里按能力映射，不校验不存在的工具名。


## 结果声明清单（38 类）

`ActionGrounding.resultClaimLabels()` 是唯一清单；测试
`allResultClaimsAreInventoried` 锁住标签集合，新增/删除声明必须同步本表与测试。
`everyResultClaimWarnsWithoutEvidenceAndPassesWithIt` 参数化覆盖**每一条**声明：
无工具时必须告警；有对应工具结果时不得告警（命令类无工具，只测告警）。

**多语言变体**：英文/印尼语声明复用同一批标签（行情、抓取、搜索、记忆、定时任务、
文档/文件、本地语料、命令），不改变 38 类清单；`Tool returned:` / `Hasil tool:` 等
框架也纳入校验。工具输出仍是中文，证据按中文原文或对应英文/印尼语 token 匹配。

| 组 | 声明 |
|---|---|
| 行情/检索 | 股票代码查询结果、行情结果、股票检索结果、新闻检索结果、搜索结果、搜索结果（来源/条数） |
| 网页 | 网页抓取结果（被拒绝）、网页抓取结果（失败）、网页抓取结果（成功）、网页正文可疑 |
| 记忆 | 记忆查询结果、记忆保存结果、记忆检索结果 |
| 定时任务 | 定时任务查询结果、定时任务创建结果 |
| 文档/文件 | 文档读取结果、文件读取成功、文件写入成功、文件写入失败、本地语料检索结果 |
| 账户 | 自选列表结果、投资画像结果 |
| 数据 | 数据覆盖度结果、数据更新状态结果、数据刷新结果 |
| 回测 | 策略列表结果、回测能力结果、回测提交结果、回测查询结果 |
| 组合 | 组合风险结果、持仓体检结果 |
| 报告/诊断 | 收盘简报结果、报告生成结果、诊断耗时结果、决策复盘结果 |
| 状态/其他 | run 状态结果、投喂箱结果、命令执行结果 |

证据规则统一：**只取本轮 `ToolRun` 对应工具结果文本**；`NEEDS_APPROVAL`/`DENIED`
不算结果；空结果文本不算“工具返回原文”；`outcome.transcript()` 里的历史工具结果
不能给本轮声明/ID 背书；命令/待办等当前无工具的声明直接告警；没有逐条状态的未迁工具
才走文本兜底。每条声明都有“无工具要告警、有对应工具结果不告警”的回归覆盖。

### Phase 2d：`deep_diagnosis` 的分析覆盖度

- 覆盖度 = `analystReports` 里有效报告数 / 7。有效 = 非空，且不是失败哨兵
  （`暂不可用` / `分析失败` / `无分析` / `无法获取` 等，短文本才判废；长报告引用这些词不算）。
- 单个 code：
  - 覆盖完整 → 成功；
  - 有结论但覆盖 1–6/7 → 计为可用，但整体 `PARTIAL`；
  - `degraded=true`（6/7 失败，PM 明说没资格判断）、0/7 有效、异常、null → 失败。
- 多 code：全完整 `OK`；有可用结果但部分覆盖不足/部分失败 `PARTIAL`；全部失败 `FAILED`。
- `full` 档：提交 run 成功计成功；部分提交失败 `PARTIAL`；无 run 服务/全部提交失败 `FAILED`。
  “已提交”不等于“已完成”，结论仍要 `get_task_status` 查；完整正文用 `get_task_result` 分页取，
摘要/分页片段都不是“没有风险”或“已给出结论”的替身。
- 摘要会打印“分析覆盖：N/7 位分析师有效”；降级结果额外标注“不构成决策建议”。
