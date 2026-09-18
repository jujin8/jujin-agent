# jujin-agent 配置说明

> 本文档由源码核对生成(`@Value`/`@Symbol` 注解、`freeway-logging.properties`、CLI 与框架 HttpModule)。
> 配置架构见文末「配置提供机制」。

## 快速开始

**零配置即可启动**——不设任何项也能起服务;只是 LLM 相关功能(诊断/聊天)会被禁用。

唯一「实质必需」项是一把 LLM key。最小可用启动:

```bash
export DEEPSEEK_API_KEY=sk-xxxx      # 或 LLM_API_KEY，二选一
mvn -pl jujin-agent-app exec:java -Dexec.mainClass=com.jujin.agent.app.AgentApp
```

启动 banner 打印 `LLM: enabled` 即表示 key 已被识别。其余配置项均有默认值,按需覆盖。

---

## 配置项清单

### 1. LLM(诊断 / 聊天核心)

| 配置项 | 作用 | 默认 | 必需性 |
|---|---|---|---|
| `LLM_API_KEY` | LLM API key | 空 | **诊断/聊天必需**(否则 `LLM: disabled`,chat 返回 503) |
| `DEEPSEEK_API_KEY` | `LLM_API_KEY` 的回退别名 | 空 | 与上者二选一 |
| `LLM_BASE_URL` | LLM 网关地址 | `https://api.deepseek.com/v1` | 可选 |
| `LLM_FAST_MODEL` | 分析师用快模型 | `deepseek-v4-flash` | 可选 |
| `LLM_DEEP_MODEL` | manager/plan/PM 用深模型 | `deepseek-v4-pro` | 可选 |
| `LLM_BACKUP_URL` | 故障转移网关 | 空 | 可选 |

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

### 3. 可选增强 / 通知

| 配置项 | 作用 | 默认 |
|---|---|---|
| `INFOWAY_API_KEY` | Infoway 增强数据(缺省则该 adapter 优雅降级) | 空 |
| `NOTIFY_WEBHOOK_URL` | 企业微信机器人通知 URL | 空 |

### 4. HTTP 服务(框架,可选)

| 配置项 | 作用 | 默认 |
|---|---|---|
| `freeway.http.server.port` | 监听端口 | `8080` |
| `freeway.http.server.host` | 监听地址 | `127.0.0.1` |

> freeway 1.3.7 起仅支持 `freeway.http.*` 前缀（旧 `freeway.web.*` 回退已移除）。

### 4.1 数据层 HTTP 传输(HttpGateway,可选)

 数据抓取客户端共享单例连接池(`DataUtils.HTTP`),传输统一由 `HttpExecutor` 执行——读超时补丁(默认 10s)、按源令牌桶限流(默认 50 req/s)、指数退避重试(300ms×2ⁿ,上限 10s)。`HttpGateway`(`DefaultHttpGateway`)重试选项统一配置:

| 配置项 | 作用 | 默认 |
|---|---|---|
| `http.maxAttempts` | 每次请求最多尝试次数(1=不重试) | `2` |
| `http.retryBackoffMs` | 重试退避基准(毫秒,指数增长,仅对传输失败重试) | `500` |

> **按源规则**：各数据源(client 静态块)经 `HttpExecutor.register(hostKey, SourceRules)` 设定自己的超时/重试/限流/状态码重试,如 `gtimg.cn`(8s/30rps)、`sinajs.cn`(8s/30rps)、`eastmoney.com`(10s/2rps/429·5xx 重试)、`tickflow.org`(12s/20rps);最长域后缀匹配。per-call 的**读超时**亦可挂在 `HttpRequest.timeout(...)` 上,显式设置优先于源规则。`LlmClient`(analyst)与 CLI 自带独立 HttpClient,不走统一执行器。

### 4.2 H2 数据库(框架 DbModule,可选)

两个 H2 库按语义隔离,每库独立连接池/页面缓存(2026-08 三库→两库合并,详见 `database-roi.md`):

| 库 | 文件 | 用途 | URL 来源 |
|---|---|---|---|
| 业务库(主库) | `store/fundamentals.mv.db` | `fin_data` 基本面 + `precomputed_factors`/`tech_indicators` 预计算因子 + 遗留空表 `stock_daily_meta`（0 行，可 DROP） | `freeway.db.url` 默认值 |
| 回测快照库 | `store/market.mv.db` | `daily_chunk` 回测热路径(按交易日打包 BLOB) + 遗留 `market_context`（0 行） | `MarketDailyStore.jdbcUrl()` 派生 |

**URL 参数**(两库对齐):`AUTO_SERVER=TRUE`(允许 h2 shell/DBeaver 跨进程查看)、`DB_CLOSE_DELAY=-1`(池空闲销毁与直连关闭竞态下保持库打开)、`MODE=MySQL`、`TRACE_LEVEL_FILE=0`(关闭文件 trace,默认会写 `*.trace.db` 残留)、`LOCK_TIMEOUT=10000`(并发写锁等待放宽,默认 2000ms 高峰易超时)、`WRITE_DELAY=1000`(批量写减半 fsync,数据可重采/重算,1s 崩溃窗口可接受)。页面缓存按库:业务库 `CACHE_SIZE=32768`(32MB,含 10.8 万行因子)、回测快照 `CACHE_SIZE=65536`(64MB,读密集)。

**磁盘压缩**: H2 MVStore 对覆盖写/删除不收缩文件，因子预计算全市场重算可膨胀至逻辑数据 10 倍以上。应用启动时自动检测并压缩：
- 阈值: `agent.db.compact-threshold-mb`（默认 **4096**，即 4GB）
- 手动压缩: 停止应用后执行 `java -cp h2.jar org.h2.tools.RunScript -url "jdbc:h2:file:~/.jujin-agent/store/fundamentals;AUTO_SERVER=TRUE" -script compact.sql`（脚本内容: `SHUTDOWN COMPACT;`）

连接池参数两库共用同一组键(主库由框架 DbModule 消费,快照库由 AppModule 读取):

| 配置项 | 作用 | 默认 |
|---|---|---|
| `freeway.db.url` | 主库 JDBC URL(含上述参数) | `jdbc:h2:file:~/.jujin-agent/store/fundamentals;AUTO_SERVER=TRUE;DB_CLOSE_DELAY=-1;MODE=MySQL;TRACE_LEVEL_FILE=0;LOCK_TIMEOUT=10000;WRITE_DELAY=1000` |
| `freeway.db.pool.max-size` | 每库最大连接数(采集 500 VT 并发写 + 诊断并发读) | `20` |
| `freeway.db.pool.connection-timeout` | 池满等待时间 | `30s` |

> 其余 `freeway.db.*` 池键(如 `pool.min-idle`、`query-timeout`)沿用框架默认。旁路库 URL 由各 Store 静态方法派生,勿在配置中覆盖(会与注册的 NamedDatabase 脱节)。

### 5. 日志

**机制**:SLF4J → **JUL(java.util.logging)**(非 Logback)。基础配置在 `jujin-agent-app/src/main/resources/freeway-logging.properties`,由框架 `JULEnhancer` 在启动早期加载(装 `JULConsoleFormatter`,并按需加文件 Handler)。SLF4J→JUL 级别映射:`TRACE→FINEST`、`DEBUG→FINE`、`INFO→INFO`、`WARN→WARNING`、`ERROR→SEVERE`。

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

### 6. CLI(仅 `jujin-agent-cli`)

| 配置项 | 作用 | 默认 |
|---|---|---|
| `FA_API_URL` | CLI 连接后端的地址 | `http://localhost:8080/api` |

### 7. 缓存清理

评分缓存（`outputs/batch/cache/`）在每次写入新缓存时自动清理：

| 配置项 | 作用 | 默认 |
|---|---|---|
| `agent.cache.max-days` | 缓存保留天数，超过该天数的旧文件自动删除 | `7` |
| `agent.db.compact-threshold-mb` | H2 数据库压缩阈值（MB），超过时启动自动压缩 | `4096` |

**清理策略**：
- 删除超过 `cacheMaxDays` 天的所有缓存文件
- 对于当前日期，只保留最新版本的缓存（删除同日期旧版本）

---

## 提供方式与优先级

所有配置由 **应用入口 `AgentConfigLoader` 装配进 `AppConfig`,各层经 `@Value` 消费**。

提供渠道(优先级 **低 → 高**):

```
~/.jujin-agent/config.json  →  application.*(classpath)  →  FREEWAY_* 环境变量  →  CLI 参数(--key=value)
```

此外:

- **裸环境变量 / `-D` 系统属性** 对 `LLM_API_KEY` / `INFOWAY_API_KEY` / `NOTIFY_WEBHOOK_URL` 三个 API key 类直接生效
  (如 `export LLM_API_KEY=sk-xxx` 或 `-DLLM_API_KEY=sk-xxx`)。
  其余 `UPPER_SNAKE` 键需经 `config.json` 或 `FREEWAY_` 前缀 env（框架级联）或 `-D` sysprop 覆盖。
- **API key 类**(`LLM_API_KEY` / `INFOWAY_API_KEY` / `NOTIFY_WEBHOOK_URL`)额外支持 `FREEWAY_` 前缀变体;
  且 `LLM_API_KEY` 缺省时自动回退到 `DEEPSEEK_API_KEY`。
  完整级联:`sysprop → env → FREEWAY_env → config.json`（门控期；与框架容器级联一致，
  无 `FREEWAY_` sysprop 层——`-DFREEWAY_x` 在容器侧不可见，门控期同样忽略）。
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

jujin-agent 是建立在 Freeway 之上的单一应用,**应用入口即配置提供者**:

- `app/AgentConfigLoader.java`(在 `AgentApp.main` 经 `.config(...)` 装配)是唯一 provider,产出**完整的** `AppConfig`:
  合并 `config.json`(嵌套扁平 + `UPPER_SNAKE` 别名)+ 框架级联(application.* → profiles → `FREEWAY_*` env → CLI)
  + API key 补全(`FREEWAY_` 前缀 + `DEEPSEEK→LLM` 回退)。
- 各层通过 `@Value`/注入从容器消费配置,**不 import 任何配置类**。
- 解析级联封装在 `app/ConfigBootstrap.java`,供 `AgentConfigLoader` 与少数「容器启动前」的门控使用
  (`AppModule` / `AnalysisModule` / `AgentApp` 判断 LLM key 是否就绪)。

> 历史上的 `ConfigStore`(data-store)与 `Config`(app)已移除;配置权威统一收归 app 入口。
