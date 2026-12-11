# CI 提速与 37 reactor 合并评估（2026-12-11）

> 结论先行：**不合并 reactor**。本机实测全量构建里测试占 ~95%，reactor 固定开销
> 只有约 14–40 秒；合并省下的时间远小于失去模块边界（engine/local/cloud/bff、
> 分模块覆盖率门、`-pl` 增量构建）的代价。CI 只做了一项低风险提速：
> `smoke.yml` 对纯文档变更 `paths-ignore`。

## 1. 环境与口径

- 机器：本机 macOS（Darwin 27.2），JDK 25，Maven 3.10.0，离线 `-o`，本地 Maven 仓库已预热。
- 数据库：本机 PostgreSQL `jujin8`（dzb/root）；测试环境变量按 AGENTS：
  `JJ_TEST_POSTGRES_URL`、`JJ_TEST_POSTGRES_USERNAME`、`JJ_TEST_POSTGRES_PASSWORD`
  以及 BFF 的 `BFF_TEST_PG_URL`/`BFF_TEST_PG_USER`/`BFF_TEST_PG_PASSWORD`。
- 前端不参与：所有命令带 `-DskipFrontend=true`。
- 测量时刻仓库无并发构建；此前另有一个 Maven 进程在跑会污染计时，已等其结束后再测。
- 这些是**本机**数字，不是 GitHub runner 数字；CI 冷缓存会显著更慢。
- 同一次推送的 GitHub `verify` 实测 10.6 分钟（`mvn clean verify` 步骤 8:18），
  CI 里 `KlineWindowBackfillTest` 已降到 0.043s，但整套 suite 的墙钟受 coverage/前端/
  runner 波动影响，本轮**没有**把 CI 总时长等比下降当作结论。

## 2. 实测数据

| 命令 | 结果 | 实际耗时 |
|---|---|---|
| `mvn -o -DskipFrontend=true -DskipTests clean install` | BUILD SUCCESS，37 个 reactor 项目 | **40.0 s** |
| `mvn -o -DskipFrontend=true -DskipTests install`（无 clean，全部已编译） | BUILD SUCCESS | **13.9 s** |
| `mvn -o -DskipFrontend=true test`（全量测试，含 PG，优化 `KlineWindowBackfillTest` 后） | BUILD SUCCESS，3241 个测试 | **161 s**（Maven 报告 02:41） |

全量测试的构成（按 Surefire 每个测试类的 `Time elapsed` 求和）：

- 测试类 642 个，测试 3241 个，测试自身耗时合计 **140.8 s**。
- 测试占全量 `test` 运行时间的约 **87%**；剩余 ~20 s 是 clean/编译/插件/生命周期开销。
- 优化前同一测试类 `KlineWindowBackfillTest` 为 **152.6 s**，原因是 30 个失败代码各走
  1s+3s 真实退避；把退避睡眠改成测试可注入、生产默认仍 `Thread::sleep` 后降到 **0.071 s**，
  全量测试从约 320 s 降到 161 s。这是本轮真正的 CI 提速。
- 当前最慢的测试类：

| 测试类 | 耗时 |
|---|---|
| `jujin-cloud :: Runner` / `CloudEntryWiringTest` | 27.5 s |
| `jujin-agent :: Local App` / `SchedulerCoordinatorTest` | 15.0 s |
| `jujin-agent :: Local App` / `ContainerWiringTest` | 9.5 s |
| `engine-llm` / `LlmDropTest` | 9.1 s |
| `engine-llm` / `LlmStreamFailureTest` | 5.1 s |

按模块的测试耗时前五：`local-app` 32.5 s、`cloud-runner` 27.7 s、
`engine-llm` 22.9 s、`cloud-core` 18.8 s、`engine-market` 7.1 s。

## 3. Reactor 固定开销

- 37 个 reactor 项目 = 根 pom + 4 个顶层聚合（engine 22 / local 6 / cloud 4 / bff 单模块）
  以及各自的子模块 pom。
- “什么都没变”的 `install` 仍要 **13.9 s**：这是 Maven 启动、模型解析、依赖/插件解析、
  37 次生命周期分派的固定成本。
- `clean install -DskipTests` 为 **40.0 s**：包含 clean、编译、打包、javadoc、install。
- 也就是说：**合并模块最多只能把 13.9–40 s 这一段压小一部分**，而全量 `test` 的 161 s
  几乎不受模块边界影响。

## 4. 模块边界的价值（合并会失去什么）

1. **分层约束可执行**：engine / local / cloud / bff 的依赖方向由 Maven 模块固化，
   架构测试与评审默认按模块看。合成一个大模块后，“cloud 不要依赖 local 实现”这类
   约束退化成人工约定。
2. **分模块覆盖率门**：`docs/ci.md` 的覆盖率为 15 个关键模块分别设线（engine-harness 80%、
   engine-memory 85%、cloud-core 64% 等）。合并后 JaCoCo 只能按包过滤，门的语义会模糊。
3. **`-pl`/`-am` 增量构建**：日常改 BFF 只构建 BFF 及其上游（本次 BFF 定向测试几秒到
   十几秒），合并后任何改动都可能触发更大重建。
4. **并行与失败隔离**：CI 可分别跑 BFF/Cloud 测试；单模块失败定位更直接。
5. **发布产物**：local/cloud/bff 的 jar 边界也是部署边界。

## 5. 决策

**不合并 37 reactor。** 数据上合并的收益上限约几十秒（占全量 ~6 分钟流水线 <10%），
且被 CI 冷缓存与测试耗时稀释；代价是上节 5 项边界与现有覆盖率门语义。

重新评估的触发条件（满足任一再看）：

- reactor 数量显著增加（例如 >60）而测试总时长不变；
- Maven 固定开销占比超过全量的 25%；
- 出现必须跨模块原子发布的场景（当前 local/cloud/bff 各自独立部署）。

## 6. 本轮 CI 提速（只做可验证的）

- `.github/workflows/smoke.yml`：`push`（main）与 `pull_request` 增加 `paths-ignore`：
  `docs/**`、`**/*.md`、`CHANGELOG.md`、`AGENTS.md`。纯文档变更不跑真实进程冒烟；
  任何代码、配置、脚本、workflow 文件变更仍触发。workflow YAML 已用 Ruby YAML 解析校验。
- 效果：文档-only PR 不再占用 3 个 smoke job（agent/cloud/nginx，单个 timeout 10–15 分钟）。

## 7. 评估过但不做的

- **`verify.yml` 加 paths-ignore**：不做。`verify` 里跑 `check-docs.py`（受控文档数字）
  与格式门，文档改动本身也需要被校验；跳过会削弱门禁。
- **Maven 并行构建（`-T`）/ 并行测试**：不做。并行测试会改变共享 PostgreSQL 的时序假设，
  且顺序不稳定会制造偶发红灯；本轮明确不上。
- **测试分片（sharding）**：暂不做。原先的大头 `KlineWindowBackfillTest` 已通过注入
  无等待退避从 152.6 s 降到 0.071 s，测试总时长已不再是主要瓶颈。
- **Maven daemon / 构建缓存**：未评估到可落地收益，暂不引入新工具。
- **合并 reactor**：见第 5 节。

## 8. 附：cloud smoke 失败修复（正确性，不是提速）

`smoke.yml` 的 cloud job 曾报
`NoClassDefFoundError: com/jujin/agent/runtime/config/HostProfile`。根因在
`jujin-cloud/cloud-http/pom.xml`：`jujin-engine-runtime` 与 `jujin-engine-llm`
被声明为 `test` scope，覆盖了 cloud-core/composition 的 compile 传递依赖，
`mvn exec:java ... CloudApp` 的运行时 classpath 因此缺这两个 jar。两处均改为 compile
（保留显式声明，便于 `dependency:analyze` 看出用途）。

修复后又暴露一处脚本过期：cloud 路由已统一为 `/internal/v1/*`
（`CloudClientHttpModule`），而 `scripts/smoke-cloud.sh` 仍探测 `/api/scheduler`。
脚本已改为 `/internal/v1/scheduler`，注释说明 `/api/**` 属 local 前缀。

验证：

- `bash scripts/smoke-cloud.sh` → `✓ cloud agent smoke 通过（health/scheduler leader/recentRuns）`。
- `mvn -o -pl jujin-cloud/cloud-http dependency:analyze` 不再出现“缺少运行时 jar”类问题；
  仍报告若干 `Used undeclared`（slf4j/freeway-boot/freeway-commons，继承自父 pom 的既有状况）
  与 `Non-test scoped test only`（runtime/llm 仅测试代码直接引用，但运行时类加载需要），
  后者是刻意选择：以运行时可启动为准，不为消除告警而把 scope 改回 test。
