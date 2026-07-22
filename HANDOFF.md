# Handoff — jujin-agent Session #1

> 写给下一个没有任何上下文的会话。读完这份文档你应该知道发生了什么、接下来做什么。

---

## 我们在做什么

**jujin-agent**（原名 freeway-agent）是一个 A 股 AI 量化 Agent 平台。基于 Freeway 框架（自研 IoC/HTTP/Boot，不是 Spring）。v0.0.11。

核心能力：全量 A 股量化评分（29 因子 × 3 策略）→ 回测引擎 → LLM 诊断（分析师/辩论/反思）→ 前端面板。附带 CLI 30+ 命令、调度器、daemon 脚本。

---

## 本次会话已完成的内容

### 基础设施
- ✅ **项目改名**: freeway-agent → jujin-agent，所有 artifactId、目录名、SCM URL、启动日志
- ✅ **数据目录重构**: `~/.freeway-agent/` → `~/.jujin-agent/{cache,config,db,state,log,run}`
- ✅ **中央调度器**: `ScheduleManager`（collect 15:30 / batch 17:00 / reflect 06:00），cron 解析，幂等手动触发
- ✅ **日志体系**: Freeway 1.3.5-SNAPSHOT 原生多文件日志：`agent.log` + `scheduler.log`
- ✅ **Daemon 脚本**: `bin/agent.sh {start|stop|restart|status|log}`
- ✅ **PID 文件 + Shutdown Hook**: `~/.jujin-agent/run/agent.pid`

### CLI
- ✅ **DTO 映射**: ApiClient 新增 ~15 个 Record DTO（Quote、ScoreItem、RecItem、KLineBar 等）
- ✅ **20/30 命令已 DTO 化**: search、batch、quote、kline、diag、latest、report、scheduler、metrics、memory、overview、screen 等
- ✅ **版本号修正**: Fa.java `@Command(version = "0.0.2")` → `"0.0.11"`
- ✅ **死代码清理**: 删除 qPath()、kPath()、aPath() 三个未引用方法

### 策略
- ✅ **艾古因子修复**: REVERSAL 加方向判断（上涨不触发）、ROADMAP 补全 4 个盲区分支
- ✅ **回测运行**: 2025-01-01 ~ 2026-07-21，Value +36.4% / Momentum +53.6% / GARP +19.6%

### 审计
- ✅ **Dev skill 重写**: `.claude/skills/dev/SKILL.md` 全部更新为新路径
- ✅ **STORAGE.md 重写**: 新目录布局、命名规则全量同步
- ✅ **废弃路由移除**: `POST /api/batch/calibrate` 已删
- ✅ **CLAUDE.md 预指令**: 5 条防止重复踩坑的规则

---

## 当前卡在哪

**scheduler.log 未验证**。Freeway 1.3.5-SNAPSHOT 的 `freeway-log.properties` 配置已就位，`AgentApp.java` 仅 2 行 path override。但因反复 kill -9 启停导致 H2 数据库损坏，最后一次启动未成功，无法验证 scheduler.log 是否正常写入。

**需要做**：
```bash
rm -rf ~/.jujin-agent/db/fundamentals.*   # 清理损坏的 H2
mvn install -DskipTests                     # 重新构建
bin/agent.sh start                          # 启动
curl http://localhost:8080/healthz
cat ~/.jujin-agent/log/scheduler.log        # 验证有内容
```

如果 scheduler.log 为空，检查是否有 H2 重连错误导致 ScheduleManager 未初始化。clean restart 应该解决问题。

---

## 项目当前结构速查

```
~/.jujin-agent/
├── cache/          ← K线、新闻、资金流等（可重建）
├── config/         ← 自选、画像、持仓、预警
├── db/             ← H2 fundamentals.mv.db
├── state/          ← 诊断记忆、回测结果、批量评分（不可丢）
├── log/            ← agent.log + scheduler.log
└── run/            ← agent.pid
```

| 模块 | 用途 | 行数 |
|---|---|---|
| jujin-agent-data-model | POJO + SPI | 小 |
| jujin-agent-data-store | 存储层 | 小 |
| jujin-agent-data-client | HTTP 客户端 | 小 |
| jujin-agent-data | 数据编排 | 中 |
| jujin-agent-strategy | 29因子评分 | 大 |
| jujin-agent-analyst | LLM诊断引擎 | 大 |
| jujin-agent-backtest | 回测 | 大 |
| jujin-agent-app | HTTP+调度+入口 | 大 |
| jujin-agent-cli | picocli 终端 | 中 |
| jujin-agent-frontend | Vue 3 前端 | 中 |

调度器端点:
- `GET  /api/scheduler` — 所有任务状态（nextRun、lastRan、耗时）
- `POST /api/scheduler/{id}/run` — 幂等手动触发

---

## 踩过的坑（绝对不要再踩）

### 1. 不要绕过 Freeway 做底层操作
Freeway 有自己的配置体系（`freeway-log.properties`、`RuntimeHook`、`Route`、`@Inject`）。不要直接 `new JULFileHandler()` 或用 `java.util.logging.Logger.getLogger("").addHandler()`——这些东西 Freeway 1.3.5 已经用 `freeway-log.properties` + `named file` 原生支持了。

### 2. 不要动 freeway-2 仓库
所有 Freeway 改动通过版本升级获取。freeway-2 源码在隔壁仅用于**查阅测试用例和接口定义**，不是用来改的。

### 3. Freeway JULFileHandler 的 flush bug
1.3.4 的 `JULFileHandler` 用 `BufferedOutputStream` 但不 `flush()`——日志卡在 8KB 缓冲区永远不落盘。**1.3.5 已修复**。如果日志不出现，先检查 Freeway 版本号。

### 4. freeway-log.properties 的 classpath 优先级
`JULEnhancer.loadFreewayConfig()` 用 `getResourceAsStream` 从 classpath 加载。freeway-commons.jar 内置了一份默认模板。如果我们的项目也在 `src/main/resources/` 放了同名文件，**exec:java 的 classpath 上 `target/classes/` 优先于 jar**，所以能加载到自定义版本。但如果构建方式变了（比如直接跑 uber-jar），顺序可能不同。

### 5. H2 锁损坏
反复 `kill -9` + `mvn exec:java` 会导致 H2 的 `fundamentals.lock.db` 残留。症状是 `No suitable driver found`。修复：`rm -rf ~/.jujin-agent/db/fundamentals.*`。

### 6. API 端点路径注意
CLI 的 `fa` 命令通过 HTTP 调后端 API。后端路由注册在 `AppModule`/`AnalysisModule`/`DataModule`。新增端点需要在这三个文件里注册 `Route.get/post/delete`。

---

## 下一步建议

1. **验证 scheduler.log**（见上方"当前卡在哪"）
2. **补充回测数据**: 等 schedule task 触发（15:30 collect / 17:00 batch），验证整个自动流水线
3. **Chat 模块**: 目前是空壳（7 个 TODO），返回 503。可能是最高价值的未完成功能
4. **剩余 CLI DTO**: ~10 个 CRUD 命令（watchlist、portfolio、alerts 等）仍用 raw JSON 提取，边际收益低
5. **开机自启**: launchd plist (macOS) 或 systemd unit (Linux)

---

## 关键配置文件

| 文件 | 用途 |
|---|---|
| `CLAUDE.md` | 项目指南（含 5 条预指令） |
| `STORAGE.md` | 数据目录布局和命名规范 |
| `jujin-agent-app/src/main/resources/freeway-log.properties` | 日志配置 |
| `bin/agent.sh` | Daemon 启停脚本 |
| `pom.xml` | Maven 配置（含 Central Snapshots 仓库） |
| `docs/configuration.md` | 配置参考 |
| `docs/strategy-design.md` | 策略与回测架构 |
