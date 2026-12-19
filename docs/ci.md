# CI 流水线与冒烟测试

> 最后更新：2026-12-19。CI 只在推送 `v*` tag 或手动触发时运行，分支 push/PR 不自动触发；
> CI 只做**可重复、无外部付费依赖**的事；真实 LLM 的完整诊断单独放手动 workflow。
> 构建统一使用 Jeno（Freeway 2.0.6 来自 Freeway Jeno 仓库，Maven POM 保留为兼容构建）。

## 流水线矩阵

| workflow | 触发 | 内容 |
|---|---|---|
| `verify.yml` | 推 `v*` tag、手动 | Jeno 全量验证：`scripts/lint.sh`（仓库 lint/架构/契约/文档守卫 + 前端 Vitest/vue-tsc/API 类型与 fetch 守卫 + Vite build）→ `scripts/build-jeno.sh --test --uber`（全量构建 + PostgreSQL 测试 + BFF 全量测试 + uber-jar）→ `scripts/jeno-coverage.sh --skip-tests`（原生 `jeno coverage` 分模块报告 + aggregate supplement + 关键模块覆盖率门）→ TUI/local_dist/e2e 冒烟 |
| `smoke.yml` | 推 `v*` tag、手动 | 真实进程冒烟：Jeno 打包后的 local Agent、Jeno `run` 启动的 Cloud Agent、生产 Nginx 配置 |
| `cloud-e2e.yml` | **仅手动** | Jeno 构建并启动 CloudApp，跑真实 LLM 的 Cloud full 诊断；需要 Secrets，9–11 分钟 |
| `package-local-dist.yml` | 推 `v*` tag、手动 | Jeno 构建前端内嵌 uber-jar → 组装 `local_dist`、跑闭环 E2E，上传分发 tar.gz 与 SHA256 |

## 质量门

```bash
# 主路径（Jeno）：仓库 lint/文档/格式/契约/边界守卫 + 前端检查与 Vite 构建
bash scripts/lint.sh

# Jeno 全量构建 + 测试（测试 fork 自动挂 tools/jacoco agent）+ uber 打包
bash scripts/build-jeno.sh --test --uber

# 原生 jeno coverage 分模块报告 + aggregate supplement + 关键模块覆盖率门
bash scripts/jeno-coverage.sh --skip-tests

# 一键全量（lint + 测试 + 覆盖率门 + uber）
bash scripts/build-jeno.sh --lint --test --coverage --uber

# Maven 兼容路径（需 Maven 仓库可解析 com.jujin8.freeway:*:2.0.6）
mvn -o -DskipFrontend=true verify
mvn -Pcoverage -DskipFrontend=true verify && python3 scripts/check-coverage.py
```

覆盖率门只对高风险模块设最低线（不追求全仓一个数）：

| 模块 | 最低行覆盖率 |
|---|---|
| `jujin-cloud/cloud-core` | 64% |
| `jujin-cloud/cloud-ops` | 55% |
| `jujin-engine/engine-abilities` | 45% |
| `jujin-engine/engine-account` | 45% |
| `jujin-engine/engine-assess` | 50% |
| `jujin-engine/engine-composition` | 12% |
| `jujin-engine/engine-content` | 40% |
| `jujin-engine/engine-harness` | 80% |
| `jujin-engine/engine-http-support` | 64% |
| `jujin-engine/engine-indicators` | 5% |
| `jujin-engine/engine-judgment` | 40% |
| `jujin-engine/engine-ledger` | 75% |
| `jujin-engine/engine-market` | 55% |
| `jujin-engine/engine-memory` | 85% |
| `jujin-engine/engine-quant` | 48% |
| `jujin-engine/engine-session` | 70% |
| `jujin-local/local-adapters` | 50% |
| `jujin-local/local-http` | 78% |
| `jujin-local/local-market` | 30% |
| `jujin-local/local-storage` | 58% |

分模块报告由各模块 `[coverage]` 配置驱动的原生 `jeno coverage --skip-tests` 生成；
`AGGREGATE_SUPPLEMENT` 中的 15 个 engine 模块额外用全仓合并 exec 生成 aggregate supplement
报告覆盖自身报告，非 engine 模块始终使用自身报告；最终由 `scripts/check-coverage.py` 按上表门槛判定。

前端 Vitest 覆盖 `safeHttpUrl`、`escapeHtml`、`renderMarkdown`、引用渲染
（`javascript:`/`data:`/相对路径退化、HTML 转义）；`npm run build` 与 Maven
`frontend-test` 都会执行。

## CI 触发与提效

- 2026-12-16 起 `verify.yml`、`smoke.yml` 只在推 `v*` tag 或手动触发时运行，
  分支 push 与 PR 不再触发；`package-local-dist.yml` 同样只由 `v*` tag 或手动触发。
  原先 `smoke.yml` 的 `paths-ignore` 规则随分支/PR 触发一并移除。
- 全量验证包含文档校验：`check-docs.py`（受控数字）与格式门在 verify 内，
  文档本身也需要校验。
- GitHub Actions 已切到 Jeno 构建：workflow 会安装最新 Jeno、执行 `scripts/lint.sh`、
  `scripts/build-jeno.sh --test --uber` 与 `scripts/jeno-coverage.sh --skip-tests`；
  Maven POM 保留为兼容构建。未引入 Maven 并行测试/构建并行，也未合并 reactor。

## 冒烟脚本（本地可直接跑）

```bash
# 1) local Agent：起 jar，检查 health/sessions/scheduler/metrics/history
bash scripts/build-jeno.sh --uber
bash scripts/smoke-agent.sh

# 2) cloud Agent：需要本机 PostgreSQL；检查 JWT 保护的 scheduler leader/recentRuns
bash scripts/build-jeno.sh
bash scripts/smoke-cloud.sh                # 默认优先 Jeno run；可设 SMOKE_RUNNER=maven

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

## 为什么不把真实 LLM 诊断放进自动 CI

- 一次 full 诊断 20+ 次 LLM 调用、9–11 分钟、真实费用；
- provider 单节点延迟尖峰会让单次耗时在 524–654s 间波动，不能当稳定门禁；
- smoke 已经覆盖“进程能起来、路由能通、SSE 不缓冲、调度租约生效”，
  真实模型链路留给手动/发布前验证。
