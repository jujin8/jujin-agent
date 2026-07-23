# Handoff — jujin-agent Session #2

> 写给下一个没有任何上下文的会话。读完这份文档你应该知道发生了什么、接下来做什么。

---

## 我们在做什么

**jujin-agent**（原名 freeway-agent）是一个 A 股 AI 量化 Agent 平台。基于 Freeway 框架（自研 IoC/HTTP/Boot，不是 Spring）。v0.0.11。

核心能力：全量 A 股量化评分（29 因子 × 3 策略）→ 回测引擎 → LLM 诊断（分析师/辩论/反思）→ 前端面板。附带 CLI 30+ 命令、调度器、daemon 脚本。

---

## 本次会话已完成的内容

### 基础设施
- ✅ **项目改名**: freeway-agent → jujin-agent（Session #1）
- ✅ **H2 数据库迁移**: `~/.freeway-agent/db/` → `~/.jujin-agent/db/`
- ✅ **scheduler.log 验证通过**: `attachSchedulerHandler()` 手工 attach `JULFileHandler`
- ✅ **Daemon 脚本**: `bin/agent.sh` PID 路径同步到 `runtime/agent.pid`

### 目录重构 — 按内容生命周期分层
- ✅ **六层布局**替代旧的 cache/config/state 平铺：
  - `config.json` — 根目录，唯一机器配置
  - `market/` ← cache/ — 外部数据（kline/news/fundflow/sectors/…）
  - `store/` ← state/ + config/ — 持久业务数据（diagnosis/watchlist/profiles/calibration/…）
  - `runtime/` ← state/checkpoint — 瞬态 24h TTL（checkpoint/backfill/agent.pid）
  - `outputs/` ← state/backtest + diagnosis/batch — 计算结果（backtest/batch/recommendations）
  - `db/` `log/` — 不变
- ✅ **24 个文件**路径常量全部更新，`STORAGE.md` 重写
- ✅ **数据迁移脚本**执行完成，旧 `cache/` `state/` `config/` `run/` `diagnosis/` 已清理
- ✅ **config.json** 移至根目录，嵌套 JSON → flatten → UPPER_SNAKE 别名验证通过

### 数据采集管线
- ✅ **全市场采集**: `DataCollector` 三层 — watchlist vs full-market, full vs stale
- ✅ **限流**: 200ms/只，只在实际抓取后 throttle
- ✅ **调度**: collect 任务改为每日 15:30 全市场增量
- ✅ **ST 过滤**: `BatchScoreEngine.scoreStock()` 自动跳过 ST/\*ST/退市

### 回测日志
- ✅ **统一日志器**: `com.jujin.agent.backtest`
- ✅ **每趟独立文件**: `backtest-{strategy}-{yyyyMMdd-HHmmss}.log`
- ✅ **完整交易流程**: BacktestEngine 启动头 + 每日明细 + 完成总结（Sharpe/Calmar/MDD/…）

### 因子审计
- ✅ **前瞻偏差**: 全链路 asOf 隔离通过（K线截断/基本面 90 天延迟/技术指标滑动窗口）

---

## 当前状态

**所有功能可用。** 服务运行中。

```bash
# 验证
curl -s http://localhost:8080/healthz
curl -s http://localhost:8080/api/scheduler          # 调度器状态
cat ~/.jujin-agent/runtime/agent.pid                 # PID
cat ~/.jujin-agent/config.json                       # 配置
```

## 项目结构速查

```
~/.jujin-agent/
├── config.json              # 机器配置 (LLM/DB/调度)
├── market/                  # 外部数据 (kline/news/fundflow/...)
├── store/                   # 持久数据 (diagnosis/watchlist/profiles/calibration)
├── runtime/                 # 瞬态 (agent.pid + checkpoint + backfill)
├── db/                      # H2
├── outputs/                 # 产出 (backtest/batch/recommendations)
└── log/                     # 日志
```

| 模块 | 用途 |
|---|---|
| jujin-agent-data-model | POJO + SPI |
| jujin-agent-data-store | 存储层 |
| jujin-agent-data-client | HTTP 客户端 |
| jujin-agent-data | 数据编排 |
| jujin-agent-strategy | 29因子评分 |
| jujin-agent-analyst | LLM诊断引擎 |
| jujin-agent-backtest | 回测 |
| jujin-agent-app | HTTP+调度+入口 |
| jujin-agent-cli | picocli 终端 |
| jujin-agent-frontend | Vue 3 前端 |

---

## 踩过的坑

### 1. 不要绕过 Freeway 做底层操作
Freeway 有自己的配置体系。不要直接 `new JULFileHandler()` 绕框架。

### 2. 不要动 freeway-2 仓库
所有 Freeway 改动通过版本升级获取。

### 3. JULEnhancer named-file handler 不保留
Freeway 的 `freeway-log.properties` 命名文件机制在 SLF4J 初始化后 handler 丢失（`handlers=0`）。当前通过启动后手工 `attachSchedulerHandler()` 绕过。

### 4. H2 锁损坏
反复 `kill -9` 后 `fundamentals.lock.db` 残留导致 `No suitable driver found`。修复：删 `.lock.db` 即可，`.mv.db` 不受影响。

### 5. mvn install 后缓存 POM 过期
项目改名后 `~/.m2/repository/` POM 未更新。`mvn clean install` 强制刷新。

### 6. mvn exec:java classpath
`TopicNormalizer` 等 data-model 类可能不在 exec:java classpath。`mvn clean install -U` 后重试。

---

## 下一步建议

1. **Chat 模块**: 空壳，返回 503。最高价值的未完成功能
2. **回测数据完备**: 跑 `POST /api/precompute/tech` + `/api/precompute/factor` 后验证完整交易日志
3. **开机自启**: launchd (macOS) 或 systemd (Linux)
4. **TechPrecomputeService 性能**: 当前 VT 并发 5500+ 只需要优化

---

## 关键文件

| 文件 | 用途 |
|---|---|
| `CLAUDE.md` | 项目指南 |
| `HANDOFF.md` | 本文件 |
| `STORAGE.md` | 目录布局 + 命名规范（已更新为分层结构） |
| `CHANGELOG.md` | 版本演进 |
| `docs/configuration.md` | 配置参考 |
| `docs/strategy-design.md` | 策略与回测架构 |
| `bin/agent.sh` | Daemon 脚本 |
| `~/.jujin-agent/config.json` | 运行时配置 |
