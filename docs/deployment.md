# 部署说明

> jujin-agent v0.1.12 | Freeway 2.0.0

---

## 环境要求

- **JDK**: 25+
- **Maven**: 3.9+（仅构建需要）
- **磁盘**: ~3GB（全市场 K 线文件 + 五个 SQLite 公开库，压缩后；以实际数据为准）
- **网络**: 腾讯行情、DeepSeek API

## 固定部署拓扑

生产/多用户部署**固定**为下面的链路，不启用服务注册中心：

```text
浏览器 / App
    │ HTTPS
    ▼
Nginx :443 / :80
    │ 只代理 BFF；不暴露 Agent
    ▼
jujin-bff :8081
    │ 身份、账户、钱包、支付
    │ BFF_AGENT_URL 固定指向 Agent
    ▼
jujin-agent (cloud profile) :8082
    │ 内部 JWT、执行、LLM、计价、账单
    ▼
LLM / 行情 / 公告 / 资金流 Provider
```

规则：

- **Nginx 只暴露 BFF**。Agent 的 `8082` 不应对公网开放，只允许 BFF 私网访问；
- BFF 与 Agent 之间使用固定的 `BFF_AGENT_URL`，不做 Fleet/服务发现；
- 多 BFF 副本时，用 Nginx 的静态 `upstream` 列实例；
- 多 Agent 副本时，在 BFF 与 Agent 之间放固定 upstream/负载均衡，把
  `BFF_AGENT_URL` 指向该固定入口；不要让 BFF 自己扫描或注册 Agent；
  双副本 LB 冒烟步骤见 [`deploy/multi-replica/README.md`](../deploy/multi-replica/README.md)；
- **默认不加载 Fleet / RegistrationModule**。只有出现动态扩缩容、跨机自动发现、
  注册中心治理等真实需求时，才增加 `freeway-ext` 与对应适配器，并单独评审；
- 多 Agent 时，基础设施 scheduler 默认自动选主：所有副本共用一个 PostgreSQL
  `cloud_scheduler_lease`，只有 leader 启动任务；任务级 `cloud_scheduler_job_lock`
  防止 leader 切换窗口重复执行。`AGENT_SCHEDULER_ENABLED=false` 仅用于让某副本
  永不成为 leader（灰度/隔离），不再是多副本必需配置。用户定时任务
  `ScheduleLoop` 走独立数据库租约。设计与验收见
  [`docs/scheduler-architecture-evaluation.md`](scheduler-architecture-evaluation.md)；
- Agent 仍只加载 `freeway-cloud` 的通用能力；`CloudModule` 不等于注册中心。

Nginx 配置已落盘为可直接复用的真实文件：

```text
deploy/nginx/jujin.conf       # 主配置（TLS、SSE、/v1、静态 SPA、/internal 拒绝）
deploy/nginx/README.md        # 安装、替换点、SSE 验证
```

安装前替换 `server_name`、证书路径、`upstream` 地址和静态目录：

```bash
sudo cp deploy/nginx/jujin.conf /etc/nginx/conf.d/jujin.conf
sudo nginx -t && sudo nginx -s reload
```

BFF 侧关键配置：

```bash
export BFF_AGENT_URL='http://agent:8082'       # BFF → Agent 固定地址
export BFF_AGENT_JWT_SECRET='<32+ 字符随机值>' # 与 Agent 的 JJ_CLOUD_JWT_SECRET 一致
```

## 快速启动

```bash
# 1. 构建
mvn clean package -DskipTests

# 2. 部署 jar（推荐用 `bin/jujin-agent.sh build`；手动方式如下）
cp jujin-agent-app/target/jujin-agent.jar ~/.jujin-agent/bin/

# 3. 准备目录（首次）
mkdir -p ~/.jujin-agent/{market,store,runtime,outputs,logs}

# 4. 配置
export LLM_API_KEY=sk-xxxx

# 5. 启动
bin/jujin-agent.sh start

# 6. 验证
curl http://localhost:8080/healthz
bin/jujin-agent.sh status
```

## 启停控制

```bash
bin/jujin-agent.sh start      # 启动
bin/jujin-agent.sh stop       # 停止
bin/jujin-agent.sh restart    # 重启
bin/jujin-agent.sh status     # 状态 + 调度器
bin/jujin-agent.sh log        # 实时日志 (stdout.log)
```

脚本可放入 `PATH` 全局调用。不依赖项目源码，只读 `~/.jujin-agent/bin/jujin-agent.jar`。

`bin/jujin-agent.sh` 内置 `build`（增量构建并部署 jar）与 `rebuild`（clean 全量构建并部署）；Windows 用 `bin/jujin-agent.bat`（等价命令）。

## 目录结构

```
~/.jujin-agent/
├── jujin-agent.jar      # 部署 jar
├── config.json          # 机器配置（可选，嵌套 JSON）
├── accounts/            # 账户私有 — 自选/画像/组合/记忆/会话/账本（不可丢）
├── market/              # 市场缓存 — K 线/新闻/资金流/板块（可重建）
├── runtime/             # 瞬态 — PID/检查点/run/job/回填进度
├── outputs/             # 产出 — 回测/批量评分/报告（可重建）
└── logs/                # 日志（100MB × 30 轮转）
```

## 配置

所有配置项支持三层级联，优先级：**-D 系统属性 > 环境变量 > config.json**。

密钥有两层（2026-11-19 起）：

- **Global**：上面这份 `config.json` / 环境变量，所有账户共享；修改后需重启。
- **数据回填**：单机版启动预热后自动在后台按窗口回填 CN 日 K（`data.backfill.auto=auto`），
  进度在「数据」页/`GET /api/data/backfill/progress`；企业版默认不自动启动，
  由运维在目标副本 `POST /api/data/backfill` 触发。quote 数据仍是各副本本地 SQLite，
  多副本共享存储尚未实现。
- **账户覆盖**：设置页「当前账户」可单独保存 `LLM_API_KEY` / `WEBSEARCH_API_KEY` /
  `WEBFETCH_API_KEY`（`account_secret`），以及 `LLM_BASE_URL` / `LLM_BACKUP_URL` /
  `LLM_FAST_MODEL` / `LLM_DEEP_MODEL`（`account_setting`）；都落
  `accounts/<id>/account.db`（cloud 为共享 Postgres 同表），保存立即生效、只花该账户额度；
  未配置自动回落 Global。账户改主网关时不会沿用全局备用网关，需要时显式配置。
  cloud profile 下设置接口**拒绝写 Global**（409），全局配置应由部署配置统一提供。

### 方式 A：环境变量

```bash
export LLM_API_KEY=sk-xxxx
export LLM_BASE_URL=https://api.deepseek.com/v1
```

### 方式 B：config.json

```json
{
  "llm": {
    "apiKey": "sk-xxxx",
    "baseUrl": "https://api.deepseek.com/v1",
    "fastModel": "deepseek-v4-flash",
    "deepModel": "deepseek-v4-pro"
  },
  "diagnosis": {
    "debateRounds": 3,
    "riskRounds": 2
  },
  "agent": {
    "investStyle": "value",
    "scheduler": {
      "collect": "30 15 * * 1-5",
      "batch": "0 17 * * 1-5",
      "reflect": "0 6 * * 1-5"
    }
  }
}
```

嵌套键自动展平为 `LLM_BASE_URL` 等大写键供 `@Value` 注入。

### 配置项清单

| 变量 | 默认值 | 说明 |
|---|---|---|
| `LLM_API_KEY` | - | API 密钥（诊断/聊天必需） |
| `LLM_BASE_URL` | `https://api.deepseek.com/v1` | API 端点 |
| `LLM_FAST_MODEL` | `deepseek-v4-flash` | 分析师模型 |
| `LLM_DEEP_MODEL` | `deepseek-v4-pro` | 深度模型 |
| `LLM_BACKUP_URL` | - | 故障转移网关 |
| `NOTIFY_WEBHOOK_URL` | - | 企业微信通知 |
| `INFOWAY_API_KEY` | - | Infoway 增强数据 |
| `DIAGNOSIS_DEBATE_ROUNDS` | `3` | 多空辩论轮数 |
| `DIAGNOSIS_RISK_ROUNDS` | `2` | 风险辩论轮数 |
| `AGENT_INVEST_STYLE` | `value` | 默认投资风格 |

## 调度器

| 任务 | Cron | 说明 |
|---|---|---|
| `collect` | `30 15 * * 1-5` | 全市场 K 线增量采集（~5500 只，跳过已新鲜的） |
| `batch` | `0 17 * * 1-5` | 全市场量化评分 + 三策略推荐 |
| `reflect` | `0 6 * * 1-5` | 诊断记忆反思结算 |

```bash
curl http://localhost:8080/api/scheduler                     # 查看状态
curl -X POST http://localhost:8080/api/scheduler/collect/run # 手动采集
curl -X POST http://localhost:8080/api/batch/run             # 手动评分
```

## 首次数据初始化

```bash
# 服务启动后 warmup 自动采集自选股。全市场数据手动跑一次：

# 全市场 K 线（首次 ~60 分钟，后续增量 ~5 分钟）
curl -s -X POST http://localhost:8080/api/scheduler/collect/run

# 批量评分（~10 秒）
curl -s -X POST http://localhost:8080/api/batch/run
```

## 旧数据迁移

旧私有根 `~/.freeway-agent` 不再自动链接到 `~/.jujin-agent`。如果机器上只有旧根，
启动会直接失败并提示；先手动迁移：

```bash
mv ~/.freeway-agent ~/.jujin-agent
```

数据迁移窗口截止 **2026-12-31**，迁移点和到期清理规则见
[`docs/migration-window.md`](migration-window.md)。

## 健康检查

```bash
curl http://localhost:8080/healthz                          # 基本健康
curl http://localhost:8080/api/health/all                   # 全量诊断
curl http://localhost:8080/api/scheduler                    # 调度器
curl 'http://localhost:8080/api/datafeed?detail=adapters'   # 数据源健康
```

## 故障处理

| 症状 | 处理 |
|---|---|
| 启动失败 `No suitable driver found` | 确认五个 SQLite 公开库所在目录可写；旧 H2 的 `store/*.lock.db` 已不再使用（可删除） |
| 端口被占用 | `lsof -i :8080` 查进程，kill 后重启 |
| `LLM: disabled` | 检查 `LLM_API_KEY` 环境变量或 config.json |
| scheduler.log 为空 | 正常现象，handler 在首次调度任务时 attach |

## 日志

```
~/.jujin-agent/logs/
├── agent.log               # 全量（100MB 轮转，保留 30 天）
├── scheduler.log           # 调度器专用
├── backtest-{S}-{ts}.log   # 回测交易日志（每趟独立）
└── stdout.log              # 进程标准输出
```

```bash
bin/jujin-agent.sh log       # stdout.log 实时
tail -f ~/.jujin-agent/logs/scheduler.log   # 调度器
```

## 开机自启（macOS）

```bash
cat > ~/Library/LaunchAgents/com.jujin.agent.plist << 'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN"
  "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
    <key>Label</key>
    <string>com.jujin.agent</string>
    <key>ProgramArguments</key>
    <array>
        <string>/bin/bash</string>
        <string>/path/to/jujin-agent/jujin-agent.sh</string>
        <string>start</string>
    </array>
    <key>RunAtLoad</key>
    <true/>
    <key>KeepAlive</key>
    <true/>
    <key>StandardOutPath</key>
    <string>/Users/$(whoami)/.jujin-agent/logs/stdout.log</string>
    <key>StandardErrorPath</key>
    <string>/Users/$(whoami)/.jujin-agent/logs/stdout.log</string>
</dict>
</plist>
PLIST

launchctl load ~/Library/LaunchAgents/com.jujin.agent.plist
```

## 开机自启（Linux systemd）

```bash
sudo cat > /etc/systemd/system/jujin-agent.service << 'UNIT'
[Unit]
Description=jujin-agent
After=network.target

[Service]
Type=forking
User=$(whoami)
ExecStart=/path/to/jujin-agent/jujin-agent.sh start
ExecStop=/path/to/jujin-agent/jujin-agent.sh stop
Restart=on-failure
RestartSec=10

[Install]
WantedBy=multi-user.target
UNIT

sudo systemctl daemon-reload
sudo systemctl enable jujin-agent
sudo systemctl start jujin-agent
```

## Cloud Agent 完整诊断 E2E

`full` 档是 **3 轮多空 + 2 轮风险、约 27 次 LLM 调用**；历史完整基线约 649s，
2026-11-18 Cloud 600519 实测 546s。因此 **300s 不是合理的 E2E 超时**，也不是产品失败。

使用脚本跑可重复的 E2E：

```bash
set -a; . ~/.jujin-agent/cloud-agent.env; set +a
./scripts/check-cloud-diagnosis-e2e.sh
```

默认超时 1200s、account `acc_cloud_e2e`、mode `full`；可通过
`CLOUD_DIAGNOSIS_TIMEOUT_SECONDS` / `CLOUD_DIAGNOSIS_MODE` / `CLOUD_DIAGNOSIS_CODE`
调整。同账户同标的同 mode 命中诊断缓存时通常 0–2s；首次完整跑用真实耗时。
