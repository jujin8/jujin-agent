---
name: dev
description: Start jujin-agent dev environment (backend + frontend) with cleanup
---

# Dev: 启动 jujin-agent 前后端联调

## 前置条件

- JDK 25+
- Maven 3.8+
- Node.js (npm)
- 工作目录(仓库根): 当前项目根目录（所有命令从根目录执行）

## 步骤

### 1. 清理端口

```bash
# 杀掉占用 8080(后端) 与 3000-3002(Vite) 的进程
lsof -ti:8080,3000,3001,3002 | xargs kill -9 2>/dev/null; sleep 2
```

### 2. 编译

```bash
mvn install -DskipTests -q
```

### 3. 启动后端

```bash
bin/agent.sh start
# 或直接: mvn -pl jujin-agent-app exec:java -Dexec.mainClass=com.jujin.agent.app.AgentApp
```

后端监听 `http://localhost:8080`。数据目录 `~/.jujin-agent/`，日志 `~/.jujin-agent/logs/agent.log`。

### 4. 启动前端

```bash
cd jujin-agent-frontend && npm install && npm run dev
```

Vite 输出 `http://localhost:3000/`。前端代理 `/api` → `:8080`。

### 5. 验证

```bash
curl -s http://localhost:8080/healthz                    # → {"status":"ok"}
curl -s http://localhost:3000/ -o /dev/null -w '%{http_code}'  # → 200
bin/agent.sh status                                      # PID + health + scheduler
```

### 6. 停止

```bash
bin/agent.sh stop
```

## 注意事项

- **LLM key**：设 `LLM_API_KEY` 或 `DEEPSEEK_API_KEY`（env / `-D` / `~/.jujin-agent/config.json`）
- **数据持久化**：`~/.jujin-agent/` 下 `market/`(外部数据)、`store/`(H2/自选/画像/诊断)、`runtime/`(瞬态)、`outputs/`(产出)
- 调度器：`bin/agent.sh status` 可查看 collect/batch/reflect 任务状态
