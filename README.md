# jujin-agent

A 股 AI 量化 Agent 平台：行情数据采集 → 49 因子 × 4 策略评分 → 回测引擎 → LLM 诊断引擎 → 前端面板。
基于自研 [Freeway](https://github.com/dzb/freeway) 框架（IoC/HTTP/Boot）开发，JDK 25+。

## 模块结构（5 后端模块）

| 模块 | 职责 |
|---|---|
| `jujin-agent-data` | 数据域：行情获取与维护（POJO/SPI、HTTP 传输、直连客户端、20 适配器、存储/缓存） |
| `jujin-agent-quant` | 回测域：选股/评分、策略定义与执行、回测引擎 |
| `jujin-agent-analyst` | 诊断域：LLM 诊断引擎（39 节点 DAG、7 分析师、多轮辩论、记忆/反思） |
| `jujin-agent-app` | 应用壳：装配 + 统一 HTTP 层（`web/HttpModule`）+ 聊天/画像/调度 |
| `jujin-agent-cli` | 独立 picocli CLI（纯 HTTP 访问后端） |

依赖链：`data ← quant/analyst ← app`。H2 两库：业务库（基本面+因子）+ 回测快照库。

## 构建与运行

```bash
mvn -pl jujin-agent-app exec:java -Dexec.mainClass=com.jujin.agent.app.AgentApp  # 启动后端 :8080
cd jujin-agent-frontend && npm install && npm run dev                                # 前端 :3000
mvn test                                                                             # 全量测试（真集成测试，需实盘 API）
```

LLM 配置（诊断必需）：`LLM_API_KEY`（或 `DEEPSEEK_API_KEY`）+ `LLM_BASE_URL`。完整配置见 `docs/configuration.md`。

## 文档索引

- `CLAUDE.md` — 项目工作指南（架构总览、API 端点速查、数据层、诊断引擎）
- `docs/architecture-review.md` — 架构重构全方案与实施进度（9→5 模块、统一 HTTP 层、H2 两库）
- `docs/database-roi.md` — H2 三库→两库合并的 ROI 评估
- `docs/configuration.md` — 配置参考（LLM/诊断/HTTP/H2/CLI）
- `docs/strategy-design.md` — 策略与回测架构
- `STORAGE.md` — 数据存储模型（目录布局、K 线格式、JSONL 缓存）
- `DATA_ARCH.md` / `DATA_SPEC.md` — 数据层架构与契约
- `docs/audit-2026-08-25.md` — 2026-08 代码审计快照（⚠️ 基于旧 9 模块架构，问题请对照当前代码核实）
