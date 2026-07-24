# 部署说明

> jujin-agent v0.0.12 | Freeway 1.3.5

---

## 环境要求

- **JDK**: 25+
- **Maven**: 3.9+（仅构建需要）
- **磁盘**: ~2GB（全市场 K 线 ~16000 文件 + H2 数据库）
- **网络**: 需访问腾讯行情 API、DeepSeek API

## 快速启动

```bash
# 1. 构建 & 部署 jar 到数据目录
mvn clean package -DskipTests
cp jujin-agent-app/target/jujin-agent.jar ~/.jujin-agent/

# 2. 准备数据目录（首次）
mkdir -p ~/.jujin-agent/{market,store,runtime,outputs,logs}

# 3. 配置（选其一）
# 方式 A: 环境变量
export LLM_API_KEY=sk-xxxx
# 方式 B: config.json
cat > ~/.jujin-agent/config.json << 'JSON'
{
  "llm": { "baseUrl": "https://api.deepseek.com/v1" }
}
JSON

# 4. 启动
bin/agent.sh start

# 5. 验证
curl http://localhost:8080/healthz
bin/agent.sh status
```

## Daemon 控制

```bash
bin/agent.sh start      # 启动（自动构建并部署 jar 到 ~/.jujin-agent/）
bin/agent.sh stop       # 优雅关闭
bin/agent.sh restart    # 重启
bin/agent.sh status     # 状态 + 调度器任务
bin/agent.sh log        # 实时日志
bin/agent.sh rebuild    # mvn clean package + 部署 jar
```

jar 部署路径：`~/.jujin-agent/jujin-agent.jar`

## 目录结构

```
~/.jujin-agent/
├── jujin-agent.jar      # 部署 jar
├── config.json          # 机器配置
├── market/              # 市场数据（K线/新闻/资金流）
├── store/               # 持久数据（诊断历史/H2/自选/画像）
├── runtime/             # 进程 PID + 检查点
├── outputs/             # 计算结果（回测/评分/推荐）
└── logs/                # 日志（auto-rotation）
```

## 配置项

| 变量 | 默认值 | 说明 |
|---|---|---|
| `LLM_API_KEY` | - | LLM API 密钥（诊断/聊天必需） |
| `DEEPSEEK_API_KEY` | - | `LLM_API_KEY` 的回退别名 |
| `LLM_BASE_URL` | `https://api.deepseek.com/v1` | API 端点 |
| `LLM_FAST_MODEL` | `deepseek-v4-flash` | 分析师快速模型 |
| `LLM_DEEP_MODEL` | `deepseek-v4-pro` | 深度模型 |
| `LLM_BACKUP_URL` | - | 故障转移网关 |
| `NOTIFY_WEBHOOK_URL` | - | 企业微信通知 |
| `INFOWAY_API_KEY` | - | Infoway 增强数据 |
| `DIAGNOSIS_DEBATE_ROUNDS` | `3` | 多空辩论轮数 |
| `DIAGNOSIS_RISK_ROUNDS` | `2` | 风险辩论轮数 |
| `AGENT_INVEST_STYLE` | `value` | 默认投资风格 |

以上变量均可写入 `~/.jujin-agent/config.json`（嵌套 JSON，自动展平为 `LLM_BASE_URL` 等 UPPER_SNAKE 键），也可通过环境变量或 `-D` 系统属性设置。优先级：**-D > 环境变量 > config.json**。

## 调度器

| 任务 | Cron | 说明 |
|---|---|---|
| `collect` | `30 15 * * 1-5` | 全市场 K 线增量采集 |
| `batch` | `0 17 * * 1-5` | 全市场量化评分 + 推荐生成 |
| `reflect` | `0 6 * * 1-5` | 诊断记忆反思 |

```bash
curl -s http://localhost:8080/api/scheduler          # 查看状态
curl -s -X POST http://localhost:8080/api/scheduler/collect/run  # 手动触发采集
```

## 首次数据初始化

服务启动后自动触发 warmup 采集自选股。全市场数据建议手动跑一次：

```bash
# 全市场 K 线（~30-60 分钟，首次慢，后续增量快）
curl -s -X POST http://localhost:8080/api/scheduler/collect/run

# 批量评分
curl -s -X POST http://localhost:8080/api/batch/run
```

## 健康检查

```bash
curl http://localhost:8080/healthz                    # 基本健康
curl http://localhost:8080/api/health/all             # 全量诊断
curl http://localhost:8080/api/scheduler              # 调度器状态
curl http://localhost:8080/api/datafeed?detail=adapters  # 数据源健康
```

## 故障处理

| 症状 | 处理 |
|---|---|
| `No suitable driver found` | 删 `~/.jujin-agent/store/fundamentals.lock.db` |
| 端口被占用 | `lsof -i :8080` 查进程，`kill` 后重启 |
| LLM: disabled | 检查 `LLM_API_KEY` 或 `DEEPSEEK_API_KEY` 环境变量 |
| scheduler.log 为空 | 重启即可（handler 启动时 attach） |
