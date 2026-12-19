# jujin-agent 配置说明

> 本文档由源码核对生成(`@Value`/`@Symbol` 注解、`freeway-logging.properties`、TUI 与框架 HttpModule)。
> 配置架构见文末「配置提供机制」。

## 快速开始

**零配置即可启动**——不设任何项也能起服务;只是 LLM 相关功能(诊断/聊天)会被禁用。

唯一「实质必需」项是一把 LLM key。最小可用启动:

```bash
export LLM_API_KEY=sk-xxxx
mvn -pl jujin-local/local-app exec:java -Dexec.mainClass=com.jujin.agent.local.AgentApp
```

启动 banner 打印 `LLM: enabled` 即表示 key 已被识别。其余配置项均有默认值,按需覆盖。

单机版也可以完全不设环境变量：启动后打开 `http://127.0.0.1:8080/setup`，
按向导「测试连接 → 保存并开始使用」写入**当前账户**的模型/网关/密钥（见 3.2），
保存后立即生效、无需重启。

---

## 配置项清单

### 1. LLM(诊断 / 聊天核心)

| 配置项 | 作用 | 默认 | 必需性 |
|---|---|---|---|
| `LLM_API_KEY` | LLM API key | 空 | **诊断/聊天必需**(否则 `LLM: disabled`,chat 返回 503) |
| `LLM_BASE_URL` | LLM 网关地址 | `https://api.deepseek.com/v1` | 可选 |
| `LLM_FAST_MODEL` | 分析师用快模型 | `deepseek-v4-flash` | 可选 |
| `LLM_DEEP_MODEL` | manager/plan/PM 用深模型 | `deepseek-v4-pro` | 可选 |
| `LLM_BACKUP_URL` | 故障转移网关（网络失败 + 主网关内容拒答） | 空 | 可选 |

Agent 侧计费（价格表在 Agent，不在 BFF）：

| 配置项 | 说明 | 默认 |
|---|---|---|
| `AGENT_BILLING_PRICES` | JSON：`{"<model>":{"currency":"CNY","inputPer1m":"<金额>","outputPer1m":"<金额>","cacheHitPer1m":"<金额>"}}` | 空 = 不出账单 |
| `AGENT_BILLING_PRICE_VERSION` | 价格版本，写入 `turn_end.billing.priceVersion` | `default` |
| `AGENT_BILLING_MODEL` | 计价模型名；空则回退 `LLM_FAST_MODEL` | 空 |

没有配置价格时 `turn_end.billing` 为 `null`，不会猜价格。价格金额单位是
“每 1M token”，输入按非缓存输入 + 缓存命中分别计价。

cloud profile 同样要求 Agent 持有 `LLM_API_KEY`。
provider key 不再经过 BFF/Gateway；`LLM_BASE_URL` 直接指向 provider 的
OpenAI 兼容地址。

### 2. 诊断行为(全可选,有默认)

| 配置项 | 作用 | 默认 |
|---|---|---|
| `DIAGNOSIS_DEBATE_ROUNDS` | 多空辩论轮数 | `3` |
| `DIAGNOSIS_RISK_ROUNDS` | 风险辩论轮数 | `2` |
| `DIAGNOSIS_DEBATE_COMPRESS` | 辩论压缩开关(也可写 config.json 嵌套 `diagnosis.debateCompress`) | `false` |
| `MEMORY_MAX_ENTRIES` | 记忆最大条目数 | `50` |
| `AGENT_INVEST_STYLE` | 默认投资风格:`value` / `garp` / `momentum` / `quant` | `value` |

> 注意：辩论轮数与 `graphs/stock-diagnosis.json` 硬编码的轮次（多空 3 轮、风险 2 轮）必须一致；
> 只改环境变量不改 JSON 会导致启动期 marker 校验失败（`validateGraphMarkers` fail-fast）。

### 2.1 对话 agent（聊天侧，全可选）

| 配置项 | 作用 | 默认 |
|---|---|---|
| `agent.context.max-chars` | 单次请求的上下文预算（成本/质量主线，窗口只做硬上限） | `120000` |
| `agent.context.output-reserve` | 模型输出预留 token（从窗口里先扣掉） | `16384` |
| `agent.tool.timeout-ms` | 单次工具调用时限；`≤0` = 不限时 | `120000` |
| `agent.turn.approval-ttl-ms` | 待确认多久算过期（下一轮开始时提示） | `600000` |
| `agent.command.audit.retention-days` | 命令审计保留天数（`cleanup` 任务清理；`<=0` 关闭） | `90` |
| `agent.memory.inject` | 每轮把**长期约束 + 最近事实**注入系统提示（约束常驻，不按时间截断） | `true` |
| `agent.memory.extract` | 回合末用快档模型**自动抽取**新的长期记忆 | `true` |
| `agent.memory.rerank` | `memory_search` 命中 ≤4 条、且是约束类查询时补 1 条**decision**（默认关：关闭 0.96/0.83，开启 0.98/0.81） | `false` |

> 记忆的两个开关是正交的：关 `inject` 只是不再自动带上（模型仍可调 `memory_search`），
> 关 `extract` 只是不再自动写（模型仍可调 `memory_write`）。
> 存储位置：`~/.jujin-agent/accounts/<id>/agent-memory/memory.json`，
> 上限 300 条，超限按写入顺序淘汰最旧。

### 3. 可选增强 / 通知

| 配置项 | 作用 | 默认 |
|---|---|---|
| `INFOWAY_API_KEY` | Infoway 增强数据(缺省则该 adapter 优雅降级) | 空 |
| `NOTIFY_WEBHOOK_URL` | 企业微信机器人通知 URL | 空 |

### 3.1 外部搜索 / 抓取（默认 DeepSeek，2026-11 起免费）

| 配置项 | 作用 | 默认 |
|---|---|---|
| `WEBSEARCH_PROVIDER` | 搜索 provider：`deepseek` / `tavily` / `brave` / `none` | `deepseek` |
| `WEBSEARCH_API_KEY` | DeepSeek 搜索凭据（其他 provider 也用这一项） | 空 |
| `WEBSEARCH_BASE_URL` | DeepSeek 搜索网关 | 官方 `https://api.deepseek.com` |
| `WEBFETCH_PROVIDER` | 抓取通道：`deepseek`（返回已抽取的 Markdown）/ `local`（自己抽正文） | `deepseek` |
| `WEBFETCH_API_KEY` | DeepSeek 抓取凭据 | 空 |
| `WEBFETCH_BASE_URL` | DeepSeek 抓取网关 | 官方 `https://api.deepseek.com` |

> DeepSeek 的 `tools/search` 与 `tools/fetch` 已免费，默认直接用它们，**不需要再配
> Tavily/Brave 或 Bing 兜底**。两个能力的关键设置彼此独立：
> - **搜索只认 `WEBSEARCH_API_KEY`**：不读取、不复用 `LLM_API_KEY`；没配就显式降级
>   （财经新闻源 → Bing 搜索页），并说明是"没密钥"而不是"没结果"。
> - **抓取用自己的 `WEBFETCH_API_KEY` 优先**；没有时，仅当 **LLM 网关也是 DeepSeek 官方**
>   （`LLM_BASE_URL` 为空或域名属于 `deepseek.com`）才复用 `LLM_API_KEY`；否则回退本地抓取并 WARN。
>
> 不会把别家 LLM 的 key 发给 DeepSeek（例如 `LLM_BASE_URL=https://api.xiaomimimo.com/v1`
> 时抓取不能用 LLM key）。配置项都支持 env / `-D` / `config.json`，优先级
> `-D` > 环境变量 > `FREEWAY_` 前缀 > `config.json`。改完需重启（值在构造期注入）。

### 3.2 设置页录入（Global 与当前账户两层）

应用「设置 → API 密钥」有两层作用域：

- **Global（唯一一份，所有账户共享）**：十个配置项都写
  `<私有根>/config.json`（白名单、原子写、保留其它配置），**保存后需重启后端生效**。
  cloud profile 下拒绝写 Global（409）：单副本改文件不会同步到其他副本，全局配置由运维统一下发。
- **当前账户（7 项）**：
  - 密钥（落 `account_secret`）：`LLM_API_KEY` / `WEBSEARCH_API_KEY` / `WEBFETCH_API_KEY`；
  - LLM 模型与网关（落 `account_setting`）：`LLM_BASE_URL` / `LLM_BACKUP_URL` /
    `LLM_FAST_MODEL` / `LLM_DEEP_MODEL`。
  两项存储都在账户自己的库（本地 `<私有根>/accounts/<id>/account.db`，cloud 为共享 Postgres），
  **保存立即生效**；未配置时**自动回落到 Global**，清除账户值即恢复回落。
  `INFOWAY_API_KEY` / `TICKFLOW_API_KEY` / `NOTIFY_WEBHOOK_URL` 没有账户行，始终走 Global；
  `WEBSEARCH_PROVIDER` / `WEBSEARCH_BASE_URL` / `WEBFETCH_PROVIDER` / `WEBFETCH_BASE_URL`
  也仍全局。

> **账户可以各自选模型和网关**：`LLM_FAST_MODEL` 用于分析师/摘要/记忆抽取，
> `LLM_DEEP_MODEL` 用于 manager/plan/PM；thinking 档沿用 deep（`LLM_THINKING_MODEL`
> 目前不被客户端读取，仅保留在旧诊断指纹里）。
>
> **换主网关时备用网关要显式填**：账户覆盖了 `LLM_BASE_URL` 但没有覆盖 `LLM_BACKUP_URL`
> 时，生效 backup 为空 —— 不沿用全局备用网关，避免把账户 key 发到无关网关。
> 只覆盖 backup 时仍使用全局主网关。
>
> **仍全局的口径**：三档 max tokens 与 `LLM_*_CONTEXT_WINDOW`、`LlmUsageTracker` 用量聚合、
> `AGENT_BILLING_MODEL` 计价模型、`ModelVersion` 观测文件；一次长跑中途改账户模型会从下一次
> 调用起生效（这是“立即生效”的代价）。
>
> **首启向导**：`/setup` 的保存动作等价于本节「当前账户」作用域（`scope=account`），
> 只写当前账户的模型/网关/密钥，不覆盖 Global；测试连接不落库、不返回上游 body。
>
> 回放/回测使用 `_replay` 账户，**不绑定任何账户配置** → 用 Global key 与 Global 模型/网关，
> 不消耗用户额度。
>
> 读取接口对密钥只回掩码（前后各 4 位），对模型/网关回明文供编辑；账户库读取失败时回落 Global
> 并 WARN，不会让诊断整条链路不可用。密钥明文落盘（与 `config.json` 同级），加密/keyring 为后续项。
> cloud 下账户自定义网关会过 SSRF 校验（拒绝 loopback/私网/链路本地/元数据地址）；
> 自建内网网关请走 Global 配置或由运维放行。

### 3.3 数据回填（单机版默认后台自动跑）

| 配置项 | 作用 | 默认 |
|---|---|---|
| `data.backfill.floor-date` | 历史回填地板日期（再早不拉） | `2018-01-01` |
| `data.backfill.window-days` | 每个窗口的日历天数（近→远分段） | `730` |
| `data.backfill.throttle-ms` | 逐股票节流 | `200` |
| `data.backfill.parallelism` | 窗口内并发股票数（1–8） | `4` |
| `data.backfill.gap-days` | 停机多少天后自动补近端窗口（更小缺口交给每日采集） | `7` |
| `data.backfill.auto` | 启动后自动回填：`auto` / `true` / `false` | `auto`（local 开，cloud 关） |

> 回填按“窗口外层、股票内层”从近到远执行，每个窗口内保存股票级断点；中断/重启后从当前
> 窗口的 cursor 继续。窗口内没有历史（未上市/长期停牌）记为 `skipped`，不计失败。
> 周/月线由本地 raw 日线派生，不再单独请求数据源。单只股票深拉用
> `refresh_data(kind=quote, codes=[...])`；窗口化回填只跑全市场。
>
> **本版行情刷新只承诺 CN**：HK/US 读取可用，但写库暂停；非 CN codes 会直接失败。
> 写库口径统一：不复权真实价 / 成交量手 / 成交额万元（旧 `quote.db` 由 V101 一次性迁移到万元；
> 迁移会把 factor 口径标记为过期：下一次**全量**预计算会清库重算，增量预计算会被拒绝直到全量完成；
> 每日采集末尾的 `sync()` 看到口径过期会**直接触发全量重算**（不会只报错等周末任务），
> 已有预计算在跑时只报告“全量重算进行中”，不重复启动）。
>
> **refresh_data 的取源参数（仅 quote）**：
> `profile` 可选 `quality`（默认，并行多源合并）/ `speed`（按实测延迟）/ `cost`（免费优先）/
> `local_first`（本地优先；刷新时本地缓存已排除，实际在网络源间排序）。
> 刷新只认**会真正写入 KlineStore 的源**（如 CN 用 tencent-fq-kline），本地缓存与不写库的源不参与。
> 需要强制单源时传 `source`：失败/0 根直接失败、不回落；与 profile 同时传时 source 优先；
> 来源 id 用 `data_sources` 查（只读台账），本地缓存/派生源不可用。
> `max_age_days>0` 且全部已是最新时返回“已是最新”（OK，正常 no-op），不是失败。
>
> 前端「数据」页显示状态、当前窗口、已写入/无历史/失败和暂停按钮。
> 企业版默认不自动启动，由运维通过 `POST /api/data/backfill` 在目标副本触发；
> quote 数据是每个副本本地 SQLite，跨副本共享存储尚未实现。

### 4. HTTP 服务(框架,可选)

| 配置项 | 作用 | 默认 |
|---|---|---|
| `freeway.http.server.port` | 监听端口 | `8080` |
| `freeway.http.server.host` | 监听地址 | `127.0.0.1` |

> freeway 1.3.7 起仅支持 `freeway.http.*` 前缀（旧 `freeway.web.*` 回退已移除）。

### 4.1 数据层 HTTP 传输（HttpGateway，可选）

 数据抓取客户端共享单例连接池(`DataUtils.HTTP`),传输统一由 `HttpExecutor` 执行——读超时补丁(默认 10s)、按源令牌桶限流(默认 50 req/s)、指数退避重试(300ms×2ⁿ,上限 10s)。`HttpGateway`(`DefaultHttpGateway`)重试选项统一配置:

| 配置项 | 作用 | 默认 |
|---|---|---|
| `http.maxAttempts` | 每次请求最多尝试次数(1=不重试) | `2` |
| `http.retryBackoffMs` | 重试退避基准(毫秒,指数增长,仅对传输失败重试) | `500` |

> **按源规则**：各数据源(client 静态块)经 `HttpExecutor.register(hostKey, SourceRules)` 设定自己的超时/重试/限流/状态码重试,如 `gtimg.cn`(8s/30rps)、`sinajs.cn`(8s/30rps)、`eastmoney.com`(10s/2rps/429·5xx 重试)、`tickflow.org`(12s/20rps);最长域后缀匹配。per-call 的**读超时**亦可挂在 `HttpRequest.timeout(...)` 上,显式设置优先于源规则。`LlmClient`(analyst)与 CLI 自带独立 HttpClient,不走统一执行器。

### 4.2 存储（SQLite，三个根）

**运行期只用 SQLite，且 URL 不由用户配置**——库文件位置由代码按三个根算出来，
配错 URL 等于让数据落到错的地方，所以不给配。要改位置就改根：`JJ_HOME`（私有根）、
`JJ_DATA`（公开数据根）。完整布局见 `STORAGE.md`。
单机发行包的 `<安装目录>/data` 为空时，显式 `JJ_DATA` 仍然优先（空目录不会挡住它），
适合用测试数据根跑 agent。

| 库 | 位置 | 装什么 |
|---|---|---|
| `quote.db` | 公开数据根 | K 线（全历史不复权）、复权因子、市场上下文、每日票池 |
| `reference.db` | 公开数据根 | 财报、新闻/公告、估值/两融/资金流/一致预期/板块快照；**同时是 freeway 主库**（`freeway.db.url` 指向它） |
| `factor.db` | 公开数据根 | 预计算因子、技术指标（体量最大；v2 紧凑表与旧 JSON 表双读） |
| `account.db` | 私有根 `accounts/<id>/` | 决策账本、归因、日程、playbook（**按账户分区**） |

> 四库布局 = account + quote + reference + factor。旧 `fundamental.db`/`event.db`/`snapshot.db`
> 若仍存在且没有 `reference.db`，启动会**直接失败**并提示用 `scripts/migrate-four-db.sh` 迁移副本。
>
> **因子按年归档**：`factor.db` 是活动库，只保留最近 `factor.archive.keep-years`（默认 2，含当前年）
> 年；更早年份在 `<data>/factor-archive/factor-YYYY.db`（只读分区，仅 v2 表 + catalog），
> 由 `manifest.json` 登记。读按 `as_of` 年份路由、活动库优先；写只写活动库。
> 轮转入口：`scripts/archive-factor-db.sh --source <factor.db> --target-dir <新目录> [--keep-years=2]`
> （副本上执行）。归档成功后会删除活动库里该年份的旧 JSON 与 v2 行；随后脚本**默认继续清理活动库
> keep-years 年份的旧 JSON 并 VACUUM**（只删"已有 v2 对应"的行，失败不删），活动库从 ~9.7GB 降到 ~0.7GB。
> 显式保留回滚数据用 `--keep-active-json`。
> **清理后 `factor.store.read=json` 不适用于已归档/已清理年份**；`auto`（默认）/`v2` 正常。
> 回滚依据是原库/副本本身，不依赖活动库里的旧 JSON。
> 手工瘦身（不归档）可用 `FactorCompactTool --purge-json --vacuum`：先全量校验，再只删"已有 v2 对应"的 JSON 行。

> **agent 工具 `archive_factor`**（dataops 能力）：对话里可触发的因子归档维护。
> 默认 `dry_run=true` 只检查并说明会不会归档/为什么不动；`dry_run=false`（WRITE，会请求确认）
> 才在同一活动库上执行归档 → 清理旧年份 JSON/v2 → VACUUM，期间持有因子库进程级写锁
> （store 读写等待），失败不删活动行。条件不满足时维持现状并说明原因：只有旧 JSON 没 v2
> （先 compact）、预计算运行中、写入进行中、磁盘不足、清单损坏、没有早于保留窗口的年份。
> 归档成功后再次调用会 no-op。参数：`dry_run`（默认 true）、`keep_years`（默认
> `factor.archive.keep-years`）。
>
> **因子的紧凑存储（v2）**：`precomputed_factors_v2` / `tech_indicators_v2` 与旧 JSON 表并存。
> 配置 `factor.store.write=v2|json|both`（**默认 `v2`**：四库/迁移后布局的"干净"状态；
> `json` 只保留给旧库/回滚，显式配置 json 且库中已有 v2/归档时会 WARN 体积退化）与
> `factor.store.read=auto|json|v2`（默认 `auto`：v2 优先、缺失回落 JSON）。
> 把副本转成 v2 用 `scripts/compact-factor-db.sh --source <factor.db> --target <副本> --verify`。

**URL 参数固定**（`StoragePaths.sqliteUrl()`）：`journal_mode=WAL`（读写并发）、
`busy_timeout=5000`（写锁冲突等 5s 而非立刻 SQLITE_BUSY）、`synchronous=NORMAL`
（WAL 下崩溃安全，少一半 fsync）、`foreign_keys=ON`（SQLite 默认关）。

> `freeway.db.url` / `freeway.db.username` / `freeway.db.password` 由
> `AgentConfigLoader` 在启动时注入（用户名是占位 `sqlite`，驱动忽略）。
> **不要手工覆盖**——覆盖后会与注册的 `NamedDatabase` 脱节。

**连接池**（框架 DbModule 消费，可调）：

| 配置项 | 作用 | 默认 |
|---|---|---|
| `freeway.db.pool.max-size` | 每库最大连接数 | `20` |
| `freeway.db.pool.connection-timeout` | 池满等待时间 | `30s` |

**膨胀处理**：SQLite 删除行后文件不会自动缩小，`VACUUM` 可**在线**执行。
启动时的清理任务只在库文件超过阈值时打一条 WARN 提示人工/定时 VACUUM。

> ⚠️ 阈值当前**硬编码 2048MB**（`ScheduledTasks.dbBloatWarn`），并不是配置项。
> 旧文档里的 `agent.db.compact-threshold-mb` 已随 H2 一起退役，别再按它配。

> 旧 H2 库（`store/*.mv.db`）**不搬也不读**；迁移窗口已关闭，运行时不会自动迁移，
> 旧数据请先走离线迁移。细节见 `STORAGE.md` 的「历史」段。

### 5. 日志

**机制**:SLF4J → **JUL(java.util.logging)**(非 Logback)。基础配置在 `jujin-local/local-app/src/main/resources/freeway-logging.properties`,由框架 `JULEnhancer` 在启动早期加载(装 `JULConsoleFormatter`,并按需加文件 Handler)。SLF4J→JUL 级别映射:`TRACE→FINEST`、`DEBUG→FINE`、`INFO→INFO`、`WARN→WARNING`、`ERROR→SEVERE`。

**默认级别**(`freeway-logging.properties`,按包):

| Logger | 级别 |
|---|---|
| 根 `.level` | `INFO` |
| `com.jujin.freeway`(框架) | `WARNING` |
| `com.jujin.agent`(含 data/analysis/backtest…) | `INFO` |

**改级别**:JUL 不认 `-Dlog.level`。两种方式——① 改 `freeway-logging.properties`(或 -D 参数 / `FREEWAY_*` 环境变量);② `-Djava.util.logging.config.file=<自定义.properties>` 完全接管。用 JUL 级别名(`FINE`=DEBUG)。例:看回测里被拒委托(涨停/跌停/T+1,`LOG.debug`)需把 backtest 调到 FINE:
```properties
com.jujin.agent.quant.backtest.level = FINE
```

**文件日志与轮转**(系统属性):

| 配置项 | 作用 | 默认 |
|---|---|---|
| `freeway.log.file=<path>` | 启用文件日志(`=auto` → `logs/<app.name 或 freeway>.log`) | `auto` |
| `-Dfreeway.log.file.max-size=<bytes>` | 单文件轮转大小 | `104857600`(100 MB) |
| `-Dfreeway.log.file.max-history=<n>` | 保留历史文件数 | `30` |
| `-Dfreeway.log.file.compress=<bool>` | 轮转文件 gzip | `true` |

**格式**:`-Dfreeway.log.format=simple`(或 env `FREEWAY_LOG_FORMAT=simple`)→ 用 JUL 默认 SimpleFormatter 取代 Freeway 自带格式;其它值忽略并告警。

**请求访问日志**:Freeway HTTP 访问日志默认关闭,可用 `freeway.http.access-log.enabled=true`(或 `FREEWAY_HTTP_ACCESS_LOG_ENABLED=true`)开启原始 access log(stdout)。BFF 独立进程始终输出单行结构化日志(`BffLog`:UTC ISO-8601 时间戳 + 级别 + `[bff] event=... key=value`,info→stdout、warn/error→stderr),每个响应带/回显 `X-Request-Id`,并对非健康探针请求记录 `http_request`(method/path/status/durationMs/requestId)。

### 5.1 可观测性指标

| 端点 | 作用 | 暴露范围 |
|---|---|---|
| `GET /metrics` | Freeway `MetricsModule` Prometheus 文本指标(`freeway_http_requests_total`、请求耗时、连接数等;cloud `ObserveModule` 组合该模块并追加 tracing) | local 本机无鉴权(直接装配 `freeway-http` 的 `MetricsModule`,不引入 `freeway-cloud`);cloud 走 `CloudAuthFilter`,需内部 JWT,不进入 BFF 白名单 |
| `GET /api/metrics` | 进程内业务指标 JSON:cache、adapters(来自 `HttpExecutor` 真实 host 请求/延迟统计)、diagnosis、llm(tokens 来自 `LlmUsageTracker`,无进程级计价源时 `estimatedCost="-"`)、dataCollection | local;cloud 运维路径 `GET /internal/v1/metrics`(BFF deny) |
| `GET /api/metrics/llm` | LLM 请求/token/缓存命中率/首 token 延迟/按模型与角色 | local;cloud `GET /internal/v1/metrics/llm`(BFF deny) |
| `GET /api/metrics/tool-freshness` 等 | 工具证据时效、辩论、失效、渠道压力 | 按各路由账户/部署边界 |

### 6. TUI(仅 `jujin-local-cli`)

| 配置项 | 作用 | 默认 |
|---|---|---|
| `TUI_API_URL` | TUI 连接后端的地址（含 `/api`） | `http://localhost:8080/api` |

### 7. 缓存清理

评分缓存（`outputs/batch/cache/`）**生产已启用**，在每次写入新缓存时自动清理：

| 配置项 | 作用 | 默认 |
|---|---|---|
| `agent.cache.max-days` | 缓存保留天数，超过该天数的旧文件自动删除 | `7` |

**清理策略**：
- 按**文件写入时间**删除超过 `cacheMaxDays` 天的缓存；回测的历史 as-of 日期不会被误删
- 对于当前日期，只保留最新版本的缓存（删除同日期旧版本）
- 写入使用临时文件 + 原子替换，避免并发回测读到半截 JSONL

---

## 提供方式与优先级

所有配置由 **应用入口 `AgentConfigLoader` 装配进 `AppConfig`,各层经 `@Value` 消费**。

提供渠道(优先级 **低 → 高**):

```
$JJ_HOME/config.json  →  application.*(classpath)  →  FREEWAY_* 环境变量  →  CLI 参数(--key=value)

# 未设置 JJ_HOME 时默认：~/.jujin-agent/config.json
```

此外:

- **裸环境变量 / `-D` 系统属性** 对 `LLM_API_KEY` / `INFOWAY_API_KEY` / `NOTIFY_WEBHOOK_URL` 三个 API key 类直接生效
  (如 `export LLM_API_KEY=sk-xxx` 或 `-DLLM_API_KEY=sk-xxx`)。
  其余 `UPPER_SNAKE` 键需经 `config.json` 或 `FREEWAY_` 前缀 env（框架级联）或 `-D` sysprop 覆盖。
- **API key 类**(`LLM_API_KEY` / `INFOWAY_API_KEY` / `NOTIFY_WEBHOOK_URL`)额外支持 `FREEWAY_` 前缀变体;
    完整级联:`sysprop → env → FREEWAY_env → config.json`（门控期；与框架容器级联一致，
  无 `FREEWAY_` sysprop 层——`-DFREEWAY_x` 在容器侧不可见，门控期同样忽略）。
- **`config.json` 跟随 `JJ_HOME`**：设置私有根后读 `$JJ_HOME/config.json`，不再固定读
  `~/.jujin-agent/config.json`；账户库、日志、配置始终落在同一个私有根。
- **`config.json`** 支持嵌套对象:会被递归扁平化并生成 `UPPER_SNAKE` 别名
  (如 `{"diagnosis":{"debateCompress":true}}` → 键 `diagnosis.debateCompress` 与 `DIAGNOSIS_DEBATE_COMPRESS`)。

### 其他配置键（代码使用、文档补充）

| 键 | 默认值 | 说明 | 生效途径 |
|---|---|---|---|
| `LLM_MAX_CONCURRENCY` | 8 | LLM 全局并发上限（429 防护） | sysprop / env / `FREEWAY_` 前缀 |
| `TICKFLOW_BASE_URL` | `https://free-api.tickflow.org` | TickFlow 源地址 | `@Value` / config.json |
| `TICKFLOW_API_KEY` | (空) | TickFlow API key | `@Value` / config.json |
| `eastmoney.minIntervalMs` | 1000 | 东方财富限速间隔 | `@Value` |
| `freeway.data.warmup.skip` | false | 跳过启动数据采集（回测数据冻结） | sysprop / env / `FREEWAY_` 前缀 |
| `freeway.http.cors.allowed-origins` | (空) | CORS 允许源 | `@Value` |
| `freeway.db.pool.min-idle` | 2 | 旁路库连接池最小空闲（主库沿用框架默认） | `@Value` / config.json |
| `agent.scheduler.infrastructure-mode` | `auto` | 基础设施调度模式：`auto` 自动选主、`off` 本副本永不成为 leader、`force` 允许选主（仍必须拿 DB 租约） | sysprop / `AGENT_SCHEDULER_INFRASTRUCTURE_MODE` |
| `agent.scheduler.enabled` | `true` | 旧布尔开关；`false` 等价 `infrastructure-mode=off`，保留兼容 | sysprop / `AGENT_SCHEDULER_ENABLED` |
| `agent.scheduler.lease.ttl-seconds` | `30` | 副本选主租约 TTL；cloud 多副本共享 `cloud_scheduler_lease` | sysprop / `AGENT_SCHEDULER_LEASE_TTL_SECONDS` |
| `agent.scheduler.lease.tick-seconds` | `10` | 续租与 standby 接管重试周期 | sysprop / `AGENT_SCHEDULER_LEASE_TICK_SECONDS` |
| `agent.scheduler.job.ttl-seconds` | `120` | 任务级锁 TTL；长任务按 TTL/3 续租 | sysprop / `AGENT_SCHEDULER_JOB_TTL_SECONDS` |
| `agent.scheduler.collect` | (内置 cron) | 采集调度 cron | sysprop / `AGENT_SCHEDULER_COLLECT` 别名 |
| `agent.scheduler.batch` | (内置 cron) | 批量评分调度 cron | sysprop / `AGENT_SCHEDULER_BATCH` 别名 |
| `agent.scheduler.reflect` | (内置 cron) | 反思调度 cron | sysprop / `AGENT_SCHEDULER_REFLECT` 别名 |
| `agent.scheduler.weekly-collect` | `0 14 * * 6` | 周六全市场周采集 cron | sysprop / `AGENT_SCHEDULER_WEEKLY_COLLECT` 别名 |
| `agent.pipeline.contract-mode` | `WARN` | DAG 读写契约校验档位：`QUIET`/`WARN`/`ERROR`（ERROR 档把契约违规升为运行失败） | 框架级联（`SymbolSource`） |
| `agent.scheduler.cleanup` | (内置 cron) | 清理调度 cron | sysprop / `AGENT_SCHEDULER_CLEANUP` 别名 |

### 环境变量示例

```bash
export LLM_API_KEY=sk-xxxx
export LLM_DEEP_MODEL=deepseek-v4-pro
export DIAGNOSIS_DEBATE_ROUNDS=3
export NOTIFY_WEBHOOK_URL=https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=xxx
```

### `~/.jujin-agent/config.json` 示例

```json
{
  "LLM_API_KEY": "sk-xxxx",
  "LLM_BASE_URL": "https://api.deepseek.com/v1",
  "LLM_FAST_MODEL": "deepseek-v4-flash",
  "LLM_DEEP_MODEL": "deepseek-v4-pro",
  "AGENT_INVEST_STYLE": "value",
  "MEMORY_MAX_ENTRIES": 50,
  "INFOWAY_API_KEY": "",
  "NOTIFY_WEBHOOK_URL": "",
  "diagnosis": {
    "debateRounds": 3,
    "riskRounds": 2,
    "debateCompress": false
  }
}
```

---

## 配置提供机制(架构)

jujin-agent 建立在 Freeway 之上，**容器 `SymbolSource` 是运行时配置的唯一入口**:

- `app/AgentConfigLoader.java`(在 `AgentApp.main` 经 `.config(...)` 装配)构造 provider 链:
  application.* / profiles / `FREEWAY_*` env / CLI / `-D` / `config.json` / 内置默认;
- 业务对象通过 `@Value`/`@Symbol`/注入的 `SymbolSource` 读配置,**不直接读环境变量**;
- 历史扁平别名(`LLM_*`、`AGENT_BILLING_*`、`AGENT_SCHEDULER_*`)也挂在同一条链上:
  `AGENT_SCHEDULER_*` 由 `scheduler/SchedulerEnvAliases`(order = `TIER_ENV`)映射回规范键;
- 优先级(高 → 低):CLI → `-D` → 环境变量(含别名层)→ application.* / profiles →
  `config.json` → 内置默认。

> 历史上的 `ConfigStore`/`Config`/`ConfigBootstrap` 已移除;配置权威统一收归 app 入口 +
> 容器 `SymbolSource`。

## 启动期配置例外(2026-11-18 审计登记)

业务代码默认只读 `SymbolSource`。以下是**容器尚未构建**时的显式例外,
由 `ConfigSourceGuardTest` 在 `mvn verify` 时守住:新增一处直接读取会让构建失败。

| 位置 | 读取方式 | 为什么保留 |
|---|---|---|
| `app/BootstrapConfig` | sysprop / env | 启动期配置的唯一读取点(jar 新鲜度、cloud JWT/Postgres 桥接) |
| `app/AgentConfigLoader` | `EnvCascade` / `user.home` | 唯一 config provider 本身 |
| `storage/EnvCascade` | sysprop / env / `FREEWAY_` | 容器未就绪时的底层 provider |
| `storage/StoragePaths`、`market/wiring/StorageWiring` | `user.home` / OS 平台目录 | 三个数据根与旧布局 fail-closed 探测必须早于容器 |
| `scheduler/SchedulerEnvAliases` | `EnvCascade` | 把 `AGENT_SCHEDULER_*` 别名接进配置链(只做映射) |

`jujin-local-cli` 是独立可执行程序(TUI),不参与 Agent 容器的配置链,守卫单独排除。

静态全局资源(分析师 LLM 预算 `LLM_ANALYST_TIMEOUT_SECONDS`、LLM 并发槽位
`LLM_MAX_CONCURRENCY`)由启动钩子 `analysis.runtime-config` 从 `SymbolSource` 初始化,
不在 static 初始化里读环境。

新增业务配置如果绕过 `SymbolSource`,视为配置来源漂移:优先修读取点,不要扩大例外表。
