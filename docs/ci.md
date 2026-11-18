# CI 流水线与冒烟测试

> 最后更新：2026-11-18。CI 只做**可重复、无外部付费依赖**的事；真实 LLM 的
> 完整诊断单独放手动 workflow，避免每次 push 都花钱和受外部延迟影响。

## 流水线矩阵

| 仓库 / workflow | 触发 | 内容 |
|---|---|---|
| `jujin-agent` / `verify.yml` | push main、PR、手动 | 全量 `mvn clean verify`（含前端、真实 PostgreSQL cloud 测试、五道架构断言） |
| `jujin-agent` / `smoke.yml` | push main、PR、手动 | 真实进程冒烟：local Agent、Cloud Agent、生产 Nginx 配置 |
| `jujin-agent` / `cloud-e2e.yml` | **仅手动** | 真实 LLM 的 Cloud full 诊断；需要 Secrets，9–11 分钟 |
| `jujin-bff` / `verify.yml` | push main、PR、手动 | BFF 全量测试（真实 PostgreSQL，含 BFF→stub Agent 的 SSE 代理 E2E） |

## 冒烟脚本（本地可直接跑）

```bash
# 1) local Agent：起 jar，检查 health/sessions/scheduler/metrics/history
mvn -pl jujin-agent-app -am package -DskipTests -DskipFrontend=true
bash scripts/smoke-agent.sh

# 2) cloud Agent：需要本机 PostgreSQL；检查 JWT 保护的 scheduler leader/recentRuns
mvn -pl jujin-agent-cloud -am install -DskipTests -DskipFrontend=true
bash scripts/smoke-cloud.sh

# 3) Nginx 生产配置：临时证书 + stub BFF；检查 301/health/internal 404/SSE no-buffer
bash scripts/smoke-nginx.sh
```

三个脚本都不调用真实 LLM，不读写真实账户/行情数据：临时 `JJ_HOME/JJ_DATA`，
默认端口 18080/18082/18081/18443（可用 `SMOKE_*` 覆盖）。

## `cloud-e2e.yml` 的 Secrets

在 GitHub 仓库 Settings → Secrets and variables → Actions 配置：

| Secret | 说明 |
|---|---|
| `LLM_API_KEY` | 模型网关 key |
| `LLM_BASE_URL` | OpenAI 兼容网关地址（到 `/v1`） |
| `LLM_FAST_MODEL` / `LLM_DEEP_MODEL` | fast/deep 模型名 |
| `JJ_CLOUD_JWT_SECRET` | 内部 JWT 密钥，至少 32 字符 |
| `JJ_CLOUD_JWT_ISSUER` / `JJ_CLOUD_JWT_AUDIENCE` | 可选，默认 `jujin-bff` / `jujin-agent` |

手动触发时可选代码、`light|full` 和客户端超时；SSE 现场会作为 artifact 保留 7 天。

## 为什么不把真实 LLM 诊断放进 push CI

- 一次 full 诊断 20+ 次 LLM 调用、9–11 分钟、真实费用；
- provider 单节点延迟尖峰会让单次耗时在 524–654s 间波动，不能当稳定门禁；
- smoke 已经覆盖“进程能起来、路由能通、SSE 不缓冲、调度租约生效”，
  真实模型链路留给手动/发布前验证。
