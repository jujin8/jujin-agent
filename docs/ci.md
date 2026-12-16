# CI 流水线与冒烟测试

> 最后更新：2026-12-16。CI 只在推送 `v*` tag 或手动触发时运行，分支 push/PR 不自动触发；
> CI 只做**可重复、无外部付费依赖**的事；真实 LLM 的完整诊断单独放手动 workflow。

## 流水线矩阵

| 仓库 / workflow | 触发 | 内容 |
|---|---|---|
| `jujin-agent` / `verify.yml` | 推 `v*` tag、手动 | 全量 `mvn -Pcoverage clean verify`（含前端 Vitest、JaCoCo 关键模块覆盖率门、真实 PostgreSQL cloud 测试、架构/文档守卫）；失败测试允许一次重跑，连续失败仍失败 |
| `jujin-agent` / `smoke.yml` | 推 `v*` tag、手动 | 真实进程冒烟：local Agent、Cloud Agent、生产 Nginx 配置 |
| `jujin-agent` / `cloud-e2e.yml` | **仅手动** | 真实 LLM 的 Cloud full 诊断；需要 Secrets，9–11 分钟 |
| `jujin-bff` / `verify.yml` | push main、PR、手动 | BFF 全量测试（真实 PostgreSQL，含 BFF→stub Agent 的 SSE 代理 E2E）；BFF/Cloud 测试各自使用独立 schema，退出时清理 |

## 质量门

```bash
# Java：全量测试 + 架构/文档守卫（快速迭代）
# 注意：-DskipFrontend=true 只跳过 Vite bundle 构建与静态资源嵌入；
# 前端 Vitest / vue-tsc / API 类型与 fetch 守卫仍会执行。
# 确实没有 npm 的环境需显式 -DskipFrontendChecks=true（并说明原因），不要靠 skipFrontend 静默跳过检查。
mvn -o -DskipFrontend=true verify

# 覆盖率门：关键模块最低线（CI 使用这两条）
mvn -Pcoverage -DskipFrontend=true verify
python3 scripts/check-coverage.py

# 前端：样式守卫 + Vitest + vue-tsc + vite build
cd jujin-webui && npm run build

# 文档状态：受控数字 + 活跃文档链接 + 已实现状态 + 运行手册 -pl 模块路径
python3 scripts/check-docs.py

# 格式门：行尾空白 / EOF 换行 / Java 制表符
python3 scripts/check-format.py

# 依赖版本唯一来源：模块 pom 不得出现字面版本
python3 scripts/check-pom-versions.py
```

覆盖率门只对高风险模块设最低线（不追求全仓一个数）：

| 模块 | 最低行覆盖率 |
|---|---|
| `jujin-local/local-market` | 20% |
| `jujin-engine/engine-abilities` | 45% |
| `jujin-engine/engine-account` | 45% |
| `jujin-engine/engine-composition` | 12% |
| `jujin-engine/engine-assess` | 50% |
| `jujin-engine/engine-content` | 40% |
| `jujin-engine/engine-harness` | 80% |
| `jujin-engine/engine-indicators` | 5% |
| `jujin-engine/engine-judgment` | 40% |
| `jujin-engine/engine-ledger` | 75% |
| `jujin-engine/engine-market` | 55% |
| `jujin-engine/engine-memory` | 85% |
| `jujin-engine/engine-quant` | 48% |
| `jujin-engine/engine-http-support` | 64% |
| `jujin-cloud/cloud-core` | 64% |

engine 模块以自己的 JaCoCo 报告为准；`engine-quant` 仍有少量数据库集成测试留在
`local-app`，仅该模块允许用 local-app aggregate 补充。

前端 Vitest 覆盖 `safeHttpUrl`、`escapeHtml`、`renderMarkdown`、引用渲染
（`javascript:`/`data:`/相对路径退化、HTML 转义）；`npm run build` 与 Maven
`frontend-test` 都会执行。

## CI 触发与提效

- 2026-12-16 起 `verify.yml`、`smoke.yml` 只在推 `v*` tag 或手动触发时运行，
  分支 push 与 PR 不再触发；`package-local-dist.yml` 同样只由 `v*` tag 或手动触发。
  原先 `smoke.yml` 的 `paths-ignore` 规则随分支/PR 触发一并移除。
- 全量验证包含文档校验：`check-docs.py`（受控数字）与格式门在 verify 内，
  文档本身也需要校验。
- 未引入 Maven 并行测试/构建并行，也未合并 reactor。实测数据与理由见
  [`ci-speed-reactor-evaluation-2026-12-11.md`](ci-speed-reactor-evaluation-2026-12-11.md)：
  本机全量 `test` 约 161 s（优化 `KlineWindowBackfillTest` 的退避等待后），其中测试占 ~87%；
  37 个 reactor 的固定开销仅 14–40 s，合并收益不足以抵消模块边界与分模块覆盖率门的损失。

## 冒烟脚本（本地可直接跑）

```bash
# 1) local Agent：起 jar，检查 health/sessions/scheduler/metrics/history
mvn -pl jujin-local/local-app -am package -DskipTests -DskipFrontend=true
bash scripts/smoke-agent.sh

# 2) cloud Agent：需要本机 PostgreSQL；检查 JWT 保护的 scheduler leader/recentRuns
mvn -pl jujin-cloud/cloud-http -am install -DskipTests -DskipFrontend=true
bash scripts/smoke-cloud.sh

# 3) Nginx 生产配置：临时证书 + stub BFF；检查 301/health/internal 404/SSE no-buffer
bash scripts/smoke-nginx.sh
```

三个脚本都不调用真实 LLM，不读写真实账户/行情数据：临时 `JJ_HOME/JJ_DATA`，
默认端口 18080/18082/18081/18443（可用 `SMOKE_*` 覆盖）。

D14 缓存多进程压测（手动，4 个独立 JVM；普通 CI 不做）：

```bash
bash scripts/check-d14-cache.sh
```

真实回测 A/B 的口径、耗时和发现的问题见
[`docs/d14-validation-2026-12-10.md`](d14-validation-2026-12-10.md)。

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
