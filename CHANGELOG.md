# Changelog — 架构演进轮次

> 最后更新: 2026-12-16 | jujin-agent v0.2.1
> 只保留最近 17 轮（R50 及以后）；更早的轮次在 `docs/archive/CHANGELOG-2026-11-earlier.md`。

## 覆盖率收敛到原生 jeno coverage（2026-12-19）

- 30 个测试模块的 `jeno.toml` 增加 `[coverage]`（agent/cli 指向 `tools/jacoco`，report 输出
  `target/site/jacoco`）；`scripts/jeno-coverage.sh` 的分模块报告与 gate 解析改由原生
  `jeno coverage --skip-tests` 完成，脚本只负责调度、合并全部 `target/jacoco.exec` 为
  `AGGREGATE_SUPPLEMENT` 的 15 个 engine 模块生成 aggregate supplement 报告，以及调用
  `scripts/check-coverage.py` 执行 20 个关键模块自定义门槛。
- 验证：`bash scripts/jeno-coverage.sh --skip-tests` 全模块原生报告与扩展报告生成通过，
  自定义覆盖率门槛全部通过；随后跑 `bash scripts/build-jeno.sh --lint --test --coverage --uber` 全量验证。

## CI 首跑修复：BacktestJobCompletionTest 时序与测试重试（2026-12-19）

- 修复 `BacktestJobCompletionTest.setupFailureMarksRunFailedAndReleasesSlot` 的断言竞态：
  `markRunFailed` 先写入 `FAILED` 状态再调用 `listener.failed`，测试只等状态变 `FAILED`
  就断言回调已发生，CI 调度下偶发失败；改为同时等待终态与回调标志。
- 30 个测试模块 `[test]` 增加 `rerunFailing = 1`，恢复原 Maven CI
  `-Dsurefire.rerunFailingTestsCount=1` 的失败重跑语义。

## Jeno 0.3.22 原生 tests.jar 发布与消费（2026-12-19）

- 升级到官方最新 Jeno 0.3.22，彻底移除 `vendor-maven` Maven 布局兼容层：
  - `scripts/build-jeno.sh` 删除 `stage_maven_test_jar`、最小 POM 生成与 Maven 布局复制；
    生产模块 `engine-market` / `cloud-core` 使用 `jeno package --test-jar` +
    `jeno publish --test-jar local:$VENDOR` 发布原生 tests.jar 伴生（tests jar + tests.sha256）。
  - `local-adapters` / `cloud-runner` / `cloud-ops` 删除 `[repos.vendor-maven]`，改为
    `[deps-dev]` 原生 `"jujin-engine-market:tests" = "vendor:0.2.1"` /
    `"jujin-cloud-core:tests" = "vendor:0.2.1"`；对应 `jeno.lock` 改为原生 `local:../vendor` tests 行。
- 验证：`bash scripts/build-jeno.sh --lint --test --coverage --uber` 全量通过（30 个模块测试 +
  20 个关键模块 JaCoCo 门槛）；全新 clone 冷构建通过，`vendor/` 无任何 Maven 布局/POM；
  `local-adapters`、`cloud-runner`、`cloud-ops` 测试通过。

## Jeno 0.3.21 构建验证与原生 test-jar（2026-12-19，已由 0.3.22 原生伴生取代）

- 当时官方最新发布为 Jeno 0.3.21（本机原先的 0.3.30 不是该 release）；`scripts/install-jeno.sh`
  已安装 0.3.21，现有 jeno.toml / jeno.lock 无需改写，全新 clone 冷构建通过。
- `scripts/build-jeno.sh` 改用 0.3.21 原生 `jeno package --test-jar` 打 engine-market /
  cloud-core 测试 jar，移除手工 `javac` + `jar` 逻辑；`jeno publish` 仍只写 Jeno 原生描述符
  （不含 tests jar，也拒绝 Maven 布局/POM），因此跨模块 `vendor-maven`（`:tests`）消费所需的
  Maven 布局同步仅保留 tests jar + 最小 POM（主 jar 仍走 Jeno 原生布局，不再复制到 Maven 布局）；
  同步更新 cloud-ops / cloud-runner / local-adapters 三处 jeno.lock 的 tests jar sha256。
- 验证：`bash scripts/build-jeno.sh --lint --test --coverage --uber` 全量通过，20 个关键模块
  覆盖率门槛通过。
- Maven 兼容现状：Maven Central 仍无 `com.jujin8.freeway:*:2.0.6`（HTTP 404），干净 Maven
  仓库构建仍需本地/私服提供 2.0.6；Jeno 0.3.21 不影响该问题。

## Jeno 构建门禁与 GitHub Actions 切换（2026-12-19）

- 新增 `scripts/lint.sh`：补齐与 Maven verify 对齐的 11 项仓库级 lint/架构/契约/文档守卫，
  并执行前端 `npm run build`（样式守卫、裸 fetch 守卫、API 类型检查、Vitest、`vue-tsc`、Vite 构建）。
- JaCoCo 覆盖率：引入 `tools/jacoco` 0.8.16 agent + CLI（校验 sha256）；各模块 `jeno.toml`
  增加 `[test]` 配置（挂 JaCoCo agent、隔离 `JJ_HOME/JJ_DATA`、`excludeTags=["network"]`），
  补齐 `TencentQuoteClientTest` 与 `HotMoneyOnlineFallbackTest` 真实网络用例的 `@Tag("network")`；
  新增 `scripts/jeno-coverage.sh`，生成分模块 JaCoCo 报告，并用合并 exec 为 engine 模块生成
  aggregate supplement，复用 `scripts/check-coverage.py` 的 20 个关键模块覆盖率门槛。
- `scripts/build-jeno.sh` 增加 `--lint` / `--coverage`，自动生成 gitignored `jeno.ws.toml`，
  测试前清理 `target/jacoco.exec`，构建后执行 `jeno verify`。
- GitHub Actions 四个 workflow 切换到 Jeno 构建：`verify.yml` 走 `scripts/lint.sh` →
  `scripts/build-jeno.sh --test --uber` → `scripts/jeno-coverage.sh --skip-tests` → TUI/local_dist/E2E；
  `smoke.yml`、`cloud-e2e.yml`、`package-local-dist.yml` 改用 Jeno 构建/运行；新增
  `scripts/install-jeno.sh`；`smoke-cloud.sh` 支持 Jeno runner（默认优先 Jeno）；
  `build-local-dist.sh` 不再调用 Maven 获取版本。
- 文档更新 README/AGENTS/docs/ci.md；Maven POM 保留为兼容构建。
- 验证：`bash scripts/build-jeno.sh --lint --test --coverage --uber` 全流程通过；
  30 个模块测试 + 20 个关键模块 JaCoCo 覆盖率门全部通过；`scripts/check-tui-jar.sh`、
  `build-local-dist.sh --skip-build`、`check-local-dist.sh`、`check-source-launcher.sh`、
  `local_dist/bin/e2e-check.sh`、`smoke-agent.sh`、`smoke-cloud.sh`（Jeno runner）均通过。

## Freeway 2.0.6 升级：恢复 local MetricsModule（2026-12-19）

- Freeway 依赖 `freeway-parent` / `freeway.version` 由 2.0.3 升级到 2.0.6：上游 PR
  `dzb/freeway#11` 将 `MetricsDefault`、`MetricsSnapshot`、`MetricsHandler` 与新的
  `com.jujin.freeway.http.metrics.MetricsModule` 拆入 `freeway-http`，`ObserveModule` 通过
  `@SubModule(MetricsModule.class)` 保留 metrics + tracing 组合。
- local-app 装配 `MetricsModule`（只使用已有的 `freeway-http` 依赖，不引入 `freeway-cloud`）：
  local `/metrics` 恢复真实 Prometheus HTTP 指标，uber-jar 仍无任何 `com.jujin.freeway.cloud` class。
- Jeno 构建同步：全部 `jeno.toml` 的 Freeway 依赖由 2.0.5 升级到 2.0.6，重新生成各模块
  `jeno.lock`（从 Freeway Jeno 仓库解析）；`scripts/build-jeno.sh` 全量构建通过。
- 恢复 `ContainerWiringTest` 的 local `/metrics` 断言与 `smoke-agent.sh` 的 `/metrics` 校验，
  更新 `docs/configuration.md` 指标口径；Jeno 构建下 local-app 459 项测试（458 通过 / 1 跳过）、
  cloud-core 166 项、engine-composition 29 项均通过，uber-jar 下 `smoke-agent.sh` 通过。
- 修复 `CloudMarketReadTest` 固定日期与系统日期耦合：样本日期改为锚定 A 股最近交易日，避免跨日
  或周末被 `fetchDailyVolumes`/K 线缓存查询窗口排除。
- 验证：`TZ=UTC mvn -o -DskipFrontend=true -Dtest='*,!HotMoneyOnlineFallbackTest,!TencentQuoteClientTest' -Dsurefire.failIfNoSpecifiedTests=false verify` 通过；`smoke-agent.sh` 与 `smoke-cloud.sh` 通过。

## 可观测性审计（2026-12-18）

- Freeway HTTP 指标：cloud 的 `CloudModule` 已内含 `ObserveModule`，新增带内部 JWT 的 `/metrics`
  可读与无 token 401 回归断言，`smoke-cloud.sh` 增加 `/metrics` 校验。local 版不引入 `freeway-cloud`
  或 `ObserveModule`（避免把 cloud 整包带入 local 与 uber-jar）；local 暂不暴露 Prometheus `/metrics`，
  继续通过 `/api/metrics` 提供业务指标，待 Freeway 通用 Metrics 模块拆入 `freeway-http` 后再接入
  （随后已随 Freeway 2.0.6 恢复，见下条）。
- `/api/metrics` 去假数据：`tokensUsed` 改读 `LlmUsageTracker` 进程级真实快照，删除无生产者的
  `LlmTokenUsage` 事件；没有进程级计价源时 `estimatedCost` 返回 `"-"`（不再伪造 `$0.00`）；
  `adapters` 直接读取 `HttpExecutor.latencyStats()` 的按 host 请求数/平均/最小/最大耗时，
  不再恒为空（`AdapterLatency` 事件保留为扩展入口）。
- BFF 日志结构化：BFF 全部 `System.out/err` 打印收敛为 `BffLog`（UTC ISO-8601 时间戳 + 级别 +
  `[bff] event=... key=value`，info→stdout、warn/error→stderr，异常附堆栈）；新增非健康探针
  `http_request` 访问日志（method/path/status/durationMs/requestId），响应统一带校验后的
  `X-Request-Id`；上游超时/不可用/未处理异常与 SSE 结算、turn 记账失败均带请求上下文记录；
  钱包退款与账单告警日志保留原字段并补级别。
- 文档与测试：`docs/configuration.md` 增补访问日志开关与 `/metrics` / `/api/metrics` 口径；
  新增 `MetricsCollector` 真实 LLM token、`HttpExecutor` host 延迟统计、`BffLog` 转义与 BFF
  requestId/响应头回归测试。
- 验证：`TZ=UTC mvn -o -DskipFrontend=true -Dtest='*,!HotMoneyOnlineFallbackTest,!TencentQuoteClientTest' -Dsurefire.failIfNoSpecifiedTests=false verify` 通过（本机外网不可达仅排除两条真实外网测试）；BFF 143 项测试通过；`smoke-agent.sh` 与 `smoke-cloud.sh` 通过。

## Public 仓库安全与供应链审计（2026-12-18）

- GitHub 权限/安全设置：开启 Secret scanning 与 push protection、Dependabot security updates；
  `main` 启用分支保护（禁止 force push/删除、要求线性历史、enforce admins）；仓库 Actions
  默认只读 token 权限，已开启 SHA pinning 强制并限制仅允许 GitHub-owned actions。
- Actions 加固：全部 workflow 增加顶层 `permissions: contents: read`；`checkout` 关闭
  `persist-credentials`；第三方 actions 固定到完整 commit SHA；`cloud-e2e` 手动输入增加白名单校验。
- 依赖修复：Maven 统一钉版修复 `alipay-sdk` 的 okhttp 3.12.13 覆盖 `wechatpay` okhttp 4.x 的冲突，
  升级 okhttp 4.12.0 / okio 3.6.0 / gson 2.15.0 / commons-codec 1.23.0 / commons-logging 1.4.0 /
  httpclient 4.5.14 / httpcore 4.4.16 / httpmime 4.5.14 / fastjson 1.2.84；`alipay-sdk` 排除
  dom4j 1.6.1 与 bcprov-jdk15on 1.62，替换为 org.dom4j:dom4j 2.2.0 与 bcprov-jdk18on 1.87；
  固定 `maven-jar-plugin` / `maven-gpg-plugin` 版本并修正 POM SCM 地址；同步更新 BFF 的
  `jeno.lock` 中同坐标依赖版本（Jeno 暂不支持跨坐标替换，dom4j/bouncycastle 仍保留其在
  Jeno 锁文件中的旧坐标）。
- 密钥与前端依赖：新增 `.gitleaks.toml`，仅允许单元测试中已知合成凭据，gitleaks 工作树与
  全历史扫描 0 命中；`npm audit` 0 漏洞，162 个锁文件包均来自 registry.npmjs.org 且带 integrity。
- 验证：`TZ=UTC mvn -o -DskipFrontend=true -Dtest='*,!HotMoneyOnlineFallbackTest,!TencentQuoteClientTest' -Dsurefire.failIfNoSpecifiedTests=false verify` 通过（本机外网不可达仅排除两条真实外网测试）；BFF 测试 140 全部通过。

## 时间/时区一致性审计（2026-12-18）

- 新增 `MarketTime`（默认 A 股业务时区 Asia/Shanghai，跨境标的按 CN/HK/US 市场时区），
  全仓生产代码清零 `LocalDate.now()` / `LocalDateTime.now()` / `LocalTime.now()` /
  `OffsetDateTime.now()` / `ZoneId.systemDefault()` 等默认时区调用，测试同步显式化。
- 修复调度时区与基准 bug：`AgentWiring` / `ChatBackground` / `WatchService` / `WatchScanner` /
  `FileDiagnosisStore` / `PostgresDiagnosisStore` 的 `Clock` 固定绑定或回落到 Asia/Shanghai；
  `CronDelay` 增加显式 `ZoneId` 重载，`SchedulerRules.nextFireAt(cron, nowMs)` 不再忽略传入
  `nowMs` 并改按 A 股时区计算，`ScheduleManager` 状态与 cron 计算同步改用显式时区。
- 修复跨时区日期漂移：本地/云端主题缓存的 `atStartOfDay` 与今天判断、市场数据网关/云端行情/
  `KlineStore`/腾讯 K 线适配器按标的所属市场时区取 today；报告对象键与归档日、会话 id 日期、
  诊断日期/节点缓存、回测/批量评分/预计算日期、画像与账本/记忆/playbook 本地时间戳、
  TUI 展示时间统一显式业务时区；`DataRootProbe` 标记时间显式 UTC。
- 守卫：`scripts/check-packages.sh` 扩展全仓检查，禁止主源码使用默认时区日期/时间 API；
  补充 cron 显式时区与 `nowMs` 回归测试。
- 验证：`TZ=UTC mvn -o -DskipFrontend=true verify` 通过（本机外网不可达，仅排除
  `HotMoneyOnlineFallbackTest` 与 `TencentQuoteClientTest` 两条真实外网测试）。

## 审计收尾：会话租约、异步收尾与版本/反思一致性（2026-12-16）

- 会话生命周期：`ClearSession` / `PermanentDeleteSession` 与 `TurnRunner` 共用 `TurnLeaseStore` 会话租约，
  检查与归档/删除期间阻止并发轮次启动，拿租约后复查存在/可见/运行/队列；`TurnRunner` 与交互入口拒绝
  已归档会话重新接收输入。
- 异步队列：`AsyncTurns` 增加任务清理后钩子；`TurnQueueDrain` / `TurnFactory` / `TurnInteractive` 在
  running 登记释放后复查队列并重新拉起 drain，修复 drain 已取空到登记移除窗口内入队消息无人消费。
- 定时任务：`ScheduleStorePort` 与本地/云存储增加 `claimManual` / `finishManual`；手动运行先占同一
  schedule 租约再执行，不修改 `next_fire_at` / 暂停状态 / 失败计数，避免与 cron 并发执行、误记失败或
  收口丢失；续租不再要求 `next_fire_at=0`。
- 云端数据版本：`CloudDataVersionStore.promote` 校验 ingest 存在、dataset 归属、非 FAILED/SKIPPED，
  拒绝 live ingest 与保留版本名，拒绝早开始晚完成的过期批次覆盖新批次，并将旧 active 降级
  `SUPERSEDED`；`ensureLiveIngest` 校验 active 行归属。
- 诊断反思：`DiagnosisMemoryStore.MemoryIO` 增加按 key 的 `saveLastReflection` / `deleteLastReflection`；
  `DiagnosisMemory` 改为逐 key 落盘并同步写操作；Cloud 用事务内 `SELECT ... FOR UPDATE` 原子合并/删除，
  本地文件按文件锁做 read-modify-write，避免整表覆盖丢更新与删除复活。
- 测试：补充归档租约拒绝、异步清理后重提、手动/定时租约隔离、版本 promote 校验、并发反思写入等回归并同步 CHANGELOG。

## 并发、事务边界与幂等性专项审计（2026-12-16）

- 会话/HITL/租约：审批恢复在取得会话租约后、执行任何已批准工具前先严格落盘 `approval_resumed` 认领，
  重试/崩溃不再重复执行写工具；`PendingApprovals` 状态追加不再吞写盘异常；`TurnRunner` 通过租约
  generation `isOwner` 在安全点/收尾前校验所有权并跳过租约丢失后的终态覆盖，`tryStart` 重置旧取消标记、
  不再在抢闸后误清即时 Stop；SSE 断开只取消所属 turnId；`TurnSteerInbox` 判定后轮次已结束时立即补结算；
  `PendingQuestions` 重试补齐缺失的回答消息；命令审计 takeover 使用 created_at fencing token，
  旧 worker 不能覆盖新结果；幂等占位失败改为 fail-closed；`InMemoryApprovalGrantStore` 使用原子 compute；
  `LlmClientRouter` 缓存查改与淘汰同锁并加在途 pin。
- 量化/行情/内容：回测完成后的账本回填改用真实今天，不再把未到期诊断/其他回测以 no_data 永久关闭；
  `FactorRowWriter` 失败/中止时丢弃部分市场快照，避免覆盖完整日快照；`TopicDataResolver` 按会话+topic
  单飞去重 live fetch/persist；预计算 reset 拒绝在运行中清表；`SectorRS` 不缓存空结果；
  `PlaybookStore.createCandidate` 唯一冲突幂等返回 false；`SiteRegistry` 写操作串行化；
  `InvalidationKindsTable` 使用原子 `n=n+1` upsert。
- 本地存储：`FileJobStore` 统一单监视器修复 save/get/cancel ABBA 死锁；`FileObjectStorage` 读写锁隔离
  对象+.meta 替换窗口；诊断写盘重试补齐历史/索引/账本；一致预期按 (code,fetchDate) 存完整数组并兼容旧格式；
  新闻按文章日期入键去重；`PayloadStore` 写入代数驱动估值/市值缓存失效；基本面全量刷新单飞；
  `FinDataStore` upsert 与 `SectorCache.append` 事务化；预警存储增加原子 update（云端 FOR UPDATE）；
  回测结果原子写；`config.json` 写入共用进程锁。
- 云/BFF：`CloudDatabase` 嵌套事务加入外层事务；`PostgresSessionStore.appendNext` 用 per-session advisory lock
  原子分配 seq+落盘+推进游标，分区 DDL 串行化；`CloudDataVersionStore.promote` 共用 dataset advisory lock；
  `PostgresRunStore.markRunning` 校验并发状态变更；年分区创建/迁移共用 advisory lock；
  插话邮箱 PostgreSQL 路径用 advisory lock 串行化容量检查+分配+插入；
  BFF 账单告警原子 claim 防多副本重复发送；充值支付链接用 `claimPayLink` 原子占位避免重复调渠道；
  退款完成/回滚/收尾按 `refund_ref` 围栏，旧退款号迟到回调不影响新退款。
- 前端/脚本：ChatView 发送同步占位防双击重复提交；`startSessionProgress` 仅 404 可从 0 回放，
  状态接口异常不再回放历史；诊断状态读取失败中止发送；auth 刷新/登录 generation 防止旧 401 清掉新会话；
  自选 RMW 按市场串行；Home 反思结果防旧响应覆盖；启停脚本精确匹配本安装 jar 并串行化启停、
  修复 dev 后端误杀其它 worktree；smoke 自动分配端口；归档/压缩目标加锁；恢复演练独立 run 目录；
  e2e SSE 输出独立临时文件并清理；同步 CHANGELOG。

## 错误处理与资源清理专项审计（2026-12-16）

- 会话/调度：`AsyncTurns` 心跳续期捕获单次 DB 异常避免周期任务被永久取消，异步任务受理失败/shutdown 排空队列时
  释放 running 登记与并发槽；`SchedulerCoordinator` 任务锁续租失败不再杀死周期续租；`CloudJobRunner` 心跳钩子
  异常不再跳过租约续期；`WatchService` 复核状态复位移入 finally；`CommandAuditStore.complete` 失败释放 RUNNING
  占位且 `SimpleCommandBus` 对 Error 也收口幂等占位；回退与问题回答事件写盘失败不再吞掉后返回成功；SSE 注销/
  shutdown 主动中断消费者并关闭 emitter，`SessionStore.purge` 清理广播锁；`ChatStreamQueue.awaitSubscriber` 正确
  识别取消；`LlmAccountContext` 包装工具执行线程。
- 量化/市场/LLM：预计算 writer 失败不再被 `writeChunks` 吞掉、`finish()` 不再超时返回假成功、主流程异常会中止并
  回收 writer 线程；增量预计算/进度落盘失败始终释放全局运行锁；批量评分与回测启动失败释放槽位/运行状态并按失败
  落库；`DabanClient` 失败冷却按池隔离并移除完成的 in-flight future；LLM 请求超时取消并关闭迟到流，重建 client
  改为优雅关闭旧 client；并行工具批次取消未完成任务并 shutdownNow；`DiagnosisRunService` 入队失败清理取消标记；
  `EventBackfillService` 启动失败回滚 running 状态。
- 本地存储：`DataL0Check` 查询异常不再伪装 0 违规；`PayloadStore` 写入失败抛 `DataWriteException`；
  `MarketDailyStore` 日快照写入事务化、读取失败抛 `DataReadException`；`PrecomputedFactorStore` 批量写入/清表
  事务化并关闭归档连接；`AccountDatabases` 迁移失败关闭连接池；`LimitUpCache` 异步写失败释放 pending；
  `FileDiagnosisStore` 写盘失败不再先把账本记为已决策；`FourDbMigration` 临时文件及 sidecar 失败清理；
  `ApiKeyStore.saveAccount` 多键保存失败回滚已写项。
- 云/BFF：`CloudDatabase` 事务改用独立单连接并按线程重定向，修复共享 Database 跨线程事务守卫导致并发请求报错；
  `BffHttpRouter` 兜底未捕获异常返回 JSON 500，`BffProxy` 区分上游超时 504/不可用 502 并保证 SSE 上游 body 关闭；
  `BffBillingService.settleTurn` 非 200 也落 PENDING 供对账；归档定时任务选主/续租/释放异常不再终止周期；
  `PostgresRunJobQueue` 坏 payload 标记 FAILED；派生数据重建失败保留 pending 区间带退避重试并接线关闭钩子；
  `CloudDataRefresh`/`CloudMarketDataGateway` 保留中断标记；因子 catalog 分配移出批量事务；对象荐股/回填游标
  写入失败显式抛出；诊断 history+index 同事务落库。
- 前端/脚本：bearer SSE 旧连接迟到帧/重连不再污染新会话；ChatView/SetupView/BacktestView 卸载保护与审批失效
  停流；诊断取消显式收口在途 Promise；market 操作错误提示与失败不污染缓存；`main.ts` 启动失败展示错误页；
  恢复演练自动 dump 在失败路径清理；`bin/precompute.sh` 区分状态接口失败与完成；`bin/jujin.sh` 启动超时回收
  子进程；`bin/jujin-agent.sh` 运行但健康检查失败时拒绝重复启动；补充回归测试并同步 CHANGELOG。

## 全面审计二轮：跨项目正确性、一致性与竞态收敛（2026-12-16）

- 会话/调度：`TurnQueueDrain` 不再对“已抢闸但 body 未执行”的条目录死循环回队，被 BUSY 拒绝的同步请求不再抽干
  活动轮插话邮箱；`TurnRunner`/Rewind 租约 generation 改为跨进程随机种子防副本撞号；`AsyncTurns` 对 BUSY 重试避免
  受理消息静默丢失；HITL 暂停保留原始 user prompt；SSE 正常完成不再误触发 cancel；`SessionStore` 广播按会话加锁，
  慢客户端不再阻塞全库；`SessionStore.live` 条件删除防误删新心跳；`ScheduleLoop` 单账户异常不再杀死周期循环；
  `ScheduleRunner` 失败不写指纹；租约 owner 不再被 NULL 通配。
- 量化/行情/诊断：回测 ADD 先钳制含费支出再计费，杜绝负现金；TTM EPS 支持 Q1/H1/Q3 同比滚动并保留亏损 EPS；
  LLM 截断抬预算被 400 拒绝时回退原预算；新闻显式日期范围不再按 60 天截断；板块事件收益/超额/MAE 使用独立权重
  分母；PM 调用失败标记 DEGRADED；QualityGuard 短报告计入失败；指标 avgVolume20 修正多算一根；交易日回退边界修正。
  心法候选 id 纳入 slice 维度、`slice_key` 改为 `pos=high` 等自解释格式，时间外检验/反例只取同切片同桶样本；
  账本角色回填按 diagnosis_id 精确查询待判行，数据不足的决策同步把角色标记 no_data，避免旧行占满 BATCH 窗口饿死新诊断。
- 本地存储：K 线前复权基准取最新 bar 当日因子、首个因子点前按 1.0，未来除权不再提前缩放历史；本地板块历史改为
  读取 `sector_snapshot` 并按日期升序/取最新；`SectorCache.signature` 空表返回空串；`FileRunStore` 状态改写串行化；
  `AccountStore` 损坏文件先备份、保存失败回滚并抛出；`FinDataStore` 读写失败抛异常且最新查询读取 announce_date；
  `/api/maintenance/ledger-import` 改读账户目录；本地启动脚本修复 pkill 正则与构建 `-am`。
  `FileObjectStorage` 生产注入经 `SymbolSource` 读取 `agent.object.max-bytes`/`max-bucket-bytes`/按 bucket 覆盖并修复
  配额从未接线；对象与 `.meta` 暂存后同时安装、失败回滚旧版本，写入/删除进程内串行，删除元数据失败回滚对象。
- 云/BFF：steer 邮箱 `DELETE RETURNING` 原子 drain；账户目录 upsert 并发安全不覆盖名称；对象列表 LIKE 转义通配符；
  S3 非目录前缀不再硬加 `/`；BFF 充值金额精度校验、微信订单号 ≤32 字符、退款回调释放 claim、TIMEOUT 账单继续对账；
  `SectorPort` 查询统一升序、`PostgresSectorHistory` 取 as-of 最新一天。
  `cloud_data_ingest.live_revision`（V40）在 live ingest 原地写入时递增，估值快照缓存与复权因子缓存键纳入
  revision，修复跨副本缓存永久滞留旧数据；BFF 新增 `BffAtomicTopupStore.markPaidAndCredit`，行锁订单 + 钱包
  `topup:<id>` 幂等入账与 PENDING→PAID 同事务，迟到回调不会在 FAILED 订单上加钱或重复入账。
- 记忆/文档/审批：统一记忆 active 顺序为最新在前，修复空查询/digest/decisionSelection 取旧条目；近义合并先判
  数字/否定再判包含；报告对象键附 reportId 哈希防同日同名覆盖；repair 读取失败不再误删索引；bodyOf 校验账户前缀；
  Alert 解析单条坏数据不截断其余；ApprovalPolicy 保留 unattended 白名单且会话授权不绕过 DENY。
- 前端：ChatView 流式消息使用响应式代理修复逐字不渲染；审批卡随会话/服务端状态清理，部分决策收回 loading；
  App 登出后允许重新启动通知/行情服务；ReportsView 请求令牌避免旧响应覆盖；BacktestView 用 VNode 渲染盈亏；
  下载统一 `downloadBlob`；云端隐藏不可用数据/美股港股入口，索引导出走统一 API client；`check-docs.py` 与 cwd 解耦；
  cloud-e2e 启动类与诊断路由修正。补齐 market store/HomeView/SetupView/SavedReportsView 与轮询视图请求令牌，
  切换市场、选股、编辑配置或快速点选时旧响应不再覆盖新状态；已存报告外链经 `safeHttpUrl`；auth 刷新在途遇登出
  不再写回 token，登录后 `/me` 偶发失败不把已登录用户留在登录页。
- 测试：补充 TTM、K 线前复权边界、同标题报告不覆盖、损坏账户备份、板块写失败、记忆空查询顺序、FinData 读失败、
  S3 非目录前缀等回归。

## 全面审计：并发围栏、失败语义与状态机修复（2026-12-16）

- 回测：待执行订单随单保存决策日分数，次日成交事件不再被当天新决策分数覆盖；
  工厂/组装阶段失败也会把 run 落 FAILED/CANCELLED 并通知监听器，不再永久停在 RUNNING；
  HTTP 失败回调同步清理 `ledgerWriter` 的 run 级状态。
- 会话/队列：`TurnLeaseStore.clearCancel` 增加 generation 围栏，`TurnRunner` 抢闸后立即清理旧取消标记；
  内存队列用 `compute` 串行化入队/出队与空桶摘除，修复并发 offer/poll 丢条目；
  `PendingQuestions` 回答/撤回同步化；local `saveQueue` 落盘失败显式抛错并回滚内存队列。
- 定时任务：`CronDelay` 支持逗号/范围并排序去重，修复含 7 的星期范围被全局替换破坏；
  拒绝日/月字段非 `*` 的表达式；`TurnSetup` 容忍 null ctx。
- 存储/云/BFF：local watchlist/alert/memory/sector 写失败改抛 `DataWriteException`，损坏自选回落改为可变副本；
  Postgres 记忆/画像无版本 save 返回真实 version；BFF 充值幂等重试按落库订单金额/渠道生成支付链接，
  退款按 `refundRef` 归属避免重复调渠道或扣款，账单重试/结算 CAS 不回退 REFUNDED 状态并修复时间参数类型。
- 收尾：`TurnLeaseStore.markStall / clearStall` 增加 generation 围栏，旧 worker 迟到心跳不能给新租约
  打标记或清掉新轮标记；`BffPaymentEventPort.markProcessed` 必须携带 `claim_token`，旧请求在 TTL 接管后
  不能把新请求的 CLAIMED 覆盖成 PROCESSED（路由对丢失 claim 返回可重试错误）。
- 测试：补齐分数归属、工厂失败、取消围栏、并发入队、队列落盘失败、损坏自选、cron 范围、版本返回、
  退款归属与账单 CAS 回归；美股行情日期用例改为相对纽约日期，避免固定日期过期。

## 剩余风险清账：边界确认与 SSE tap 回归（2026-12-16）

- 补齐 `BffStreamTapTest#invalidUtf8BytesAreReplacedWithoutBlockingLaterTurnEnd`，
  钉住“非法 UTF-8 按替换字符处理、不阻断后续 turn_end 解析”的已接受行为。
- `docs/deployment.md` 补充 `BFF_MAX_REQUEST_BYTES` 进程级配置说明。
- `docs/risk-register.md` 清账：内部可推进项全部移入已收口；PAY-1/CLD-1/CLD-2/
  CLD-4/CLD-5/CLD-6/CLD-9 作为已确认边界/策略单独列示，不再混在剩余风险中；
  剩余仅外部资源项（PAY-4/OPS-1/2/3）与等待/暂缓项（WAIT-1..4）。

## CLD-8：cloud API 契约全量命名 schema（2026-12-16）

- `scripts/gen-cloud-contract.py` 重写路由映射：`/internal/v1/*` 按同路径 `/api/*` + 同方法复用
  local OpenAPI 操作（含 `parameters`/`requestBody`/`responses` 及递归组件依赖）；
  `GET /internal/v1/analysis/batch/status` 显式映射到 local POST 同 handler schema。
- cloud-only 3 条单独建模：`/metrics/storage`（`StorageStatsView`）、`/chat/stream`
  （`ChatStreamRequest` + text/event-stream）、`/billing/turns/{sessionId}/{turnId}`
  （`TurnBillView` / `BillingAmount` / `BillingUsage` / `BillingUsageLine`）。
- 重新生成 `contracts/cloud-internal.openapi.json`：104 ops 全部绑定命名 schema，成功响应无裸
  `object`；`scripts/check-contracts.py` 增加裸 `object` 成功响应守卫；同步
  `docs/api-contracts.md`、`docs/remaining-closeout-2026-12-11.md`、`docs/risk-register.md`。

## CLD-7：本地对象存储四参分页（2026-12-16）

- `FileObjectStorage` 覆盖四参 `list(bucket, prefix, limit, offset)`：按与二参一致的
  `modifiedAt` 降序/同时间 `key` 升序分页，遍历目录时只用有界堆保留 `offset+limit`
  条候选，不再先收集整个 bucket 再内存切片；二参旧语义保留。
- `InMemoryObjectStorage` 四参直接过滤/排序/分页；新增 `FileObjectStorageTest`
  分页与全量顺序一致性用例。

## CLD-3：云端通知 SSE fetch 鉴权（2026-12-16）

- `jujin-webui/src/stores/notification.ts` 改为按 `getApiHost().sse.auth` 选择传输：
  本地继续 `EventSource`；cloud/bearer 使用 `api.stream('/api/events/stream')` 的 fetch +
  ReadableStream（携带 `Authorization: Bearer` 并走 401 刷新），支持 SSE 帧解析、EOF/异常
  退避重连（10s→5min）与 `disconnectEvents()` 清理。
- `App.vue` 登录后对本地与云端都建立通知流；登出/认证失效时断开并重置重连状态。
- 新增通知 store 测试：bearer host 走 fetch-stream 并解析 `analysis:done`、disconnect
  中止 AbortController；原 EventSource URL 映射与重连 timer 去重用例保持通过。

## RUN-2：队列租约操作 fencing（2026-12-16）

- `PostgresRunJobQueue.heartbeat/complete/fail/retry` 改为接收 `RunLease(ownerId, attempt)`，
  所有 SQL 条件统一为 `state='LEASED' AND lease_owner=? AND attempts=? AND lease_until > ?`；
  同 worker 重领（attempt 递增）后旧 attempt 的续约/终态/重试全部返回 false，避免旧心跳
  延长新租约或旧执行覆盖新 attempt 的队列状态。
- `CloudJobRunner` 把 claim 时构造的 `taskLease` 同时传给 handler、心跳和
  `queue.complete/fail/retry`，队列 CAS 被拒绝时记录日志并停止；领域终态与队列操作共享
  同一组 fencing token。
- 测试：`PostgresRunJobQueueTest` 覆盖旧 attempt 的 heartbeat/complete/fail/retry 全拒绝、
  owner 不匹配拒绝、新 attempt 正常完成；`WorkerLeaseTakeoverTest`/`WorkerProcessMain`、
  `CloudJobRunnerTest`、`CloudJobRunnerLeaseTest` 同步新签名并通过。

## PAY-3：回调事件永久去重归档（2026-12-16）

- **V12 迁移**：新增 `bff_payment_event_archive(provider, event_id, event_type,
  processed_at, archived_at)` 主键 `(provider,event_id)`，永久保留最小去重键。
- **归档**：`BffPaymentEventPort.purgeProcessedBefore` 改为 `archiveProcessedBefore`；
  `BffPostgresPaymentEventStore` 用单条 CTE 原子执行 `DELETE ... RETURNING` + `INSERT
  ... ON CONFLICT DO NOTHING`，只移动超过保留期的 `PROCESSED` 行，返回移出条数；
  `BFF_PAYMENT_EVENT_RETENTION_DAYS=0` 仍表示不归档。
- **永久去重**：`claim` 循环先查归档表，命中直接返回 `PROCESSED`；插入 `CLAIMED` 后再次
  检查归档，覆盖“检查归档与归档移动并发”的竞态，命中时删除刚插入的 claim 行；归档事件
  极晚重试不再进入业务处理，也不在主表留下 `CLAIMED`。
- **维护日志**：清理任务字段 `paymentEventsPurged` 改为 `paymentEventsArchived`。
- **测试**：更新/新增 `BffPaymentEventStoreTest`（只归档旧 PROCESSED、归档后 claim 返回
  PROCESSED 且主表无残留、归档表已存在时幂等、极晚重试归档命中）；同步 V12 迁移断言与
  `BffTestPg.clean` 归档表 truncate；更新 `deployment.md`、`refactor-state.md`、
  `migration-window.md`、`risk-register.md`。

## RUN-1：失租终态原子性（2026-12-15）

- **fencing token**：新增 `RunLease(ownerId, attempt)`；cloud worker 把队列
  `lease_owner + attempts` 随执行传给 handler。`RunStore.finishGuarded(...)` 默认回退
  `finish` 供 local 使用；`PostgresRunStore` 覆盖为单条 `UPDATE cloud_run ... WHERE
  status IN ('QUEUED','RUNNING') AND EXISTS (SELECT 1 FROM cloud_run_job j WHERE
  j.run_id=cloud_run.run_id AND j.state='LEASED' AND j.lease_owner=? AND j.attempts=?
  AND j.lease_until > ?)`，队列租约失配/过期/run 已终态时返回 false 不写。
- **执行链路**：`CloudJobHandler` 增加带 `RunLease` 的 `execute/fail` 重载（旧签名保留兼容）；
  `CloudJobRunner` 构造并透传租约；`DiagnosisCloudJobHandler` 透传给
  `DiagnosisRunService.executeQueued(..., lease, abandoned)`，`fail` 改用 guarded finish；
  `DiagnosisRunService` 所有终态分支经 `finishGuarded`，被拒绝时丢弃结果并清理孤儿全文。
  保留 `abandoned` 探针用于提前停手/跳过对象写入；`cancel`/`interruptLeftovers` 与本地路径不变。
- **测试**：`PostgresRunStoreGuardedFinishTest` 覆盖 owner/attempt/过期/接管/已终态；
  `DiagnosisRunAbandonedTest` 覆盖失租后 guarded finish 拒绝并清理结果对象；
  `CloudJobRunnerTest`、`CloudJobRunnerLeaseTest`、`PostgresRunJobQueueTest` 通过。

## PAY-2：退款查无单重发策略（2026-12-15）

- **数据**：`bff_topup` 新增 V11 迁移 `refund_reason`（首次退款原因，重发请求保持一致）与
  `refund_reissue_attempts`（自动重发审计计数，不设硬上限）。
- **渠道分类**：`RefundResult.status` 明确 `SUCCESS`/`PROCESSING`/`FAILED`/`NOT_FOUND`；
  微信 `refund` 归一 `CLOSED/ABNORMAL → FAILED`，明确 4xx 业务拒绝返回 `FAILED`、5xx/429/
  系统错误抛未知异常；支付宝 `refund` 业务失败返回 `FAILED`、`20000`/`SYSTEM_ERROR` 等
  视为未知异常；查询 `NOT_FOUND` 映射保持不变。
- **服务状态机**：初始退款遇到网络超时/5xx/未知结果时保持 `REFUNDING`（HTTP 200 返回当前
  订单）并安排对账，不再立即回退钱包；后台对账 `NOT_FOUND` 前两次退避，之后使用原
  `refundRef` + 原金额 + 原原因重发，重发 `SUCCESS` 完成、`FAILED` 回退钱包、
  `PROCESSING`/未知继续退避；手工对账查询仍只读，显式 `SUCCESS/FAILED` 仍走
  `completeRefund`。
- **测试**：新增/更新退款重发、宽限、原因持久化、重发失败/未知、初始退款未知结果、
  legacy 无原因默认值、支付宝失败分类、微信错误分类及 V11 迁移断言；全量退款/回调测试通过。
- **文档**：同步 `bff-refund-reconcile.md`、`payment-real-account-integration.md`、
  `migration-window.md`、`risk-register.md`。

## 剩余风险收口（二）：退款查无单 / 回调 claim / SSE 泄漏 / 错误体（2026-12-15）

- **退款崩溃窗口**：`BffPaymentProvider` 新增带订单号的 `queryRefund(orderId, refundId)`；
  支付宝实现 `alipay.trade.fastpay.refund.query`（`out_trade_no` + `out_request_no`，
  `REFUND_SUCCESS`/空/交易不存在分别映射 SUCCESS/NOT_FOUND/NOT_FOUND）；微信
  `queryByOutRefundNo` 把 `RESOURCE_NOT_EXISTS`/404 映射为 `NOT_FOUND`，并把
  `CLOSED`/`ABNORMAL` 归一为 `FAILED`。后台对账对 `NOT_FOUND` 留两次宽限后回退
  `PAID` 并退回钱包（渠道退款单以 refundRef 幂等，后续成功仍可收敛）。新增
  reconcile/closed/支付宝查询/微信状态归一测试，更新退款对账文档。
- **支付回调 claim 所有权**：`bff_payment_event` 新增 `V10` 迁移 `claim_token`；
  `ClaimResult` 返回持有 token，`release` 只删除 token 仍匹配的 `CLAIMED`，
  防止超过 TTL 被接管后旧请求把新 claim 误释放。接管 TTL 支持
  `BFF_PAYMENT_EVENT_CLAIM_TTL_SECONDS`，陈旧 claim 清理天数支持
  `BFF_PAYMENT_EVENT_STALE_CLAIM_DAYS`（默认 7）；测试覆盖旧 token release 不误删新 claim。
- **SSE 泄漏**：`NotifyEvent.WatchReview.toSse()` 不再输出 `accountId`，与其余账户内
  事件一致；`NotifyEventTest` 覆盖。
- **对象存储分页**：`CloudObjectStorage` 四参 `list` 委托当前后端；`S3ObjectStorage`
  按其 `ListObjectsV2` 页（`max-keys` + `continuation-token`）只拉到 `offset+limit`，
  不再全量拉取；二参旧语义（全部 + modifiedAt 降序）保留。补充 S3 假服务端翻页测试。
- **错误 envelope**：BFF 的 `not_found`/`unauthenticated`/`rate_limited`/
  `upstream_interrupted` 与本地命令/定时任务/心法/报告/账户过滤/行情回填的手写错误
  统一补齐 `code`（保留原 `error` 文案与附加字段）；`BffJson.error` 支持可选
  `details`；local `ErrorText` schema 增加可选 `code` 并同步快照/契约/前端类型。
- **构建文档**：新增 `scripts/gen-local-openapi.sh`（生成快照 → 同步契约副本 →
  重生成前端类型 → 跑契约守卫）；修正 README/AGENTS 对 `-DskipFrontend` 与
  `-DskipFrontendChecks` 的说明。

## 剩余风险收口：租约 / 云端流式鉴权 / 退款回调（2026-12-15）

- **TurnRunner**：执行段 finally 的取消失败、重建收尾、取消标记读取、clearCancel
  各自独立兜底，任一 RuntimeException 不再跳过状态写回；写状态失败时外层 finally
  再补一次非 RUNNING 写回；兜底释放租约前也保证清理取消标记。新增
  `TurnRunnerLeaseLeakTest#executionFinallyFailureStillFinalizesStateAndReleasesLease`。
- **CloudJobRunner**：失租并 interrupt 后等 handler 最多 1s；handler 忽略中断时放弃
  join 并继续消费下一条 job（失租 job 仍不写终态）。新增
  `CloudJobRunnerLeaseTest#handlerIgnoringInterruptDoesNotBlockLoopAfterLeaseLost`。
- **WebUI cloud SSE**：诊断流在 `sse.auth=bearer` 时改用 `api.stream` 的 fetch +
  ReadableStream（带 Authorization 与 401 刷新），本地仍用 `EventSource`；云端头部
  隐藏“采集”并加函数级 cloud guard。新增 `diagnosis.spec.ts`。
- **退款回调**：`findByRefundRef` 在当前 `refund_ref` 被新退款覆盖后，可回落到
  `bff_wallet_tx` 的 `refund-topup:<id>:<ref>` 定位历史订单；`completeRefund` 对
  过期 refundRef 幂等忽略（不 404、不改新退款/钱包），`manualReconcile` 对过期
  refundRef 返回 409 `REFUND_REF_STALE`。新增 stale 回调回归用例。
- **generic 支付回调**：PAID 通知必须携带 `amount`（缺失 `400 INVALID_REQUEST`），
  不再走不校验金额的兼容分支；同步更新测试与支付联调文档。

## Cloud 契约收紧：metrics 域（2026-12-15）

- `scripts/gen-cloud-contract.py` 把 cloud `/internal/v1/metrics*` 的 6 条路由全部绑定到命名
  schema：`SystemReport`、`LlmReport`、`DebateReport`、`InvalidationReport`、
  `ToolFreshnessReport`（从 local OpenAPI 快照复用同一组 handler/DTO 组件）与
  `StorageStatsView`（独立定义）。其余 cloud 路由仍为通用 object，按域继续收紧。
- `scripts/check-contracts.py` 增加三份契约的 `$ref` 完整性校验，悬空 schema 引用直接失败。
- 同步 `docs/api-contracts.md` 与 `docs/remaining-closeout-2026-12-11.md`（cloud 操作数 104）。

## 删除 diagnose 别名与空归档分区 SKIPPED（2026-12-14）

- **C5**：确认仓库内无客户端调用 `GET /internal/v1/diagnose/{code}` 与
  `/diagnose/{code}/stream`（与 `/analysis/{code}[/stream]` 同一 handler），
  删除两条别名路由、同步从 BFF 代理白名单移除，并重新生成
  `contracts/cloud-internal.openapi.json`（106 → 104 ops，allow 97 → 95）。
- **B4**：定位到 `FactorArchiveImporter` 在归档分区 0 行时调用 `versions.failed` ——
  空分区是可选的“没有数据”，改为 `versions.skipped`（status=SKIPPED，不 promote、
  不报故障）。新增空分区导入测试。

## 审计 P2 批量收口（2026-12-14）

- **资金/安全**：generic 支付回调带 `amount` 时走三参 `markPaid` 校验金额；账单
  `markRefunded` 加 `status='SETTLED'` CAS（重复退款幂等）；支付宝回调增加
  timestamp/notify_time 重放窗口（缺失/超窗 401）；BFF 所有请求体读取统一上限
  （`BFF_MAX_REQUEST_BYTES` 默认 1 MiB，413），SSE tap 改增量 UTF-8 解码。
- **cloud 一致性**：会话归档按“每月一个事务”（INSERT+DROP+元数据删除）；
  `CloudFactorCatalog.idOf` 唯一键冲突有限重试；`ObjectStoragePort.list` 增加
  limit/offset 分页（默认 2 参行为不变）。
- **账户/运维**：`UserProfileStore.save` 原子写；`FileSessionRepository` 账户根改用
  `StoragePaths.ACCOUNTS_DIR`；`CloudJwtVerifier` 的 aud 数组任一匹配即通过；
  scheduler/metrics 运维路由注释明确“只允许私网直连，不加 BFF 白名单”。
- **前端/脚本**：`bin/jujin.sh stop` 收窄 pkill；`-DskipFrontend=true` 只跳 Vite
  bundle，Vitest/vue-tsc/API 类型与 fetch 守卫生效（无 npm 需显式
  `-DskipFrontendChecks=true` 并说明）；`gen-api-types.mjs` 支持
  `type: ["string","null"]`；`client.ts` 401 刷新 single-flight；Settings/Setup
  失败响应统一 `{error, code}` 并同步本地 OpenAPI 契约。
- B4/C5 在本轮先保留、随后一轮定位并处理（见下一节：空归档分区 SKIPPED、
  diagnose 别名删除）。

## 前端 SSE 宿主映射、steer hitl 与预计算跨线程写入（2026-12-14）

- **P1-w2/W3**：`notification.ts` / `diagnosis.ts` 不再把 `/api` 写死，改用
  `apiUrl()`（cloud 下映射到 `/bff/v1`）；通知重连 timer 保存为单实例、旧连接/已替换
  连接的 error 不再调度重复重连；新增 `notification.spec.ts` 覆盖映射与 timer 去重。
- **P1-e3**：`TurnSteerInbox` 记录每条插话原始的 `hitl` 标志，残余补充转排队时沿用原值
  （非交互会话不再被硬编码成需要审批）；重启后存量 note 无记录时回落 `true`（保守）。
  新增 `leftoversKeepOriginalHitlFlag` 回归测试。
- **P0-1**：cloud 预计算的 `FactorWriteSession` 用 ThreadLocal 识别 staging ingest，
  但 `pref-writer` / `tech-writer` 在独立线程写 → 读不到 session，回落到 active version，
  staging 为空导致新版本永远 promote 不了。`FactorWriteSessionPort.Session` 新增
  `runScoped`（默认直通），`PostgresFactorStore` 在派生线程上 save/restore 绑定；
  `FactorRowWriter`、`TechPrecomputeService` 的 writer 写入经 `runScoped`，
  `FactorPrecomputeService` 把 session 透传到两个 writer。`FactorWriteSessionTest`
  新增跨线程写入并 promote 的用例。

## 调度拨锁原子性（c4）与事务口径（c3）（2026-12-14）

- **c4**：`PostgresSchedulerJobs.tryStart` 的三步（抢锁 upsert / 把上一轮 RUNNING 标
  INTERRUPTED / 插入新 RUNNING）收进单个事务；`finish` 的落终态 + 释放任务锁同样
  同事务，避免“run 已终态但锁仍占着”和“锁已换 owner 但 run 账本不一致”。
  测试用 trigger 注入“写新 run 失败”，断言锁仍归旧 owner、旧 run 仍 RUNNING。
- **c3**：审计指出的“cloud 不能在共享 Database 上开事务”是文档过时而非运行时缺陷；
  AGENTS 的事务口径已在前一轮改为与代码一致（freeway ScopedValue 事务可用，保持短小）。
  本轮顺手更新 `PostgresSchedulerLease` 注释里过时的“避开跨线程事务守卫”说法。
- 未处理：q2（按决定不建模）。

## 复权写原子性、全市场采集异步与失租停手（2026-12-14）

- **P1-l1**：`QuoteBars.replaceAdjFactors` 的 DELETE+INSERT 改为同一事务，写失败抛
  `DataWriteException`（不再吞异常）；`AdjFactorStore.save` 写失败不会污染缓存，
  库里旧因子随事务回滚保留（测试用 trigger 在 INSERT 阶段注入失败验证）。
- **P1-l2**：`POST /api/data/collect?scope=all` 不再同步占用 HTTP 线程：转后台虚拟线程
  执行并返回 202；进程内单飞，重复触发 409。
- **P1-c2**：Cloud Runner 心跳失租后不再让旧 worker 继续跑完并写终态：
  - `CloudJobHandler.onLeaseLost` 回调；handler 在独立虚拟线程执行，失租时
    通知 handler → 中断执行线程 → 跳过 `finishOrRetry`（不 complete/retry/fail）；
    消费循环不被中断，继续处理下一条 job。
  - `DiagnosisRunService.signalCancelLocal` 只置本地取消信号不写共享状态；
    `executeQueued(..., abandoned)` 在失租后不 markRunning、不写对象/终态；
    `DiagnosisCloudJobHandler` 按 runId 接线（带 active 集合防迟到回调）。
  - `PostgresRunJobQueue` 的 heartbeat/complete/retry/fail 增加 `lease_until > now`
    条件：租约过期后旧 worker 不能再续约或覆盖队列终态，即使尚未被重领。
  - 新增 `CloudJobRunnerLeaseTest`、`DiagnosisRunAbandonedTest`、队列过期租约用例。
- 未处理：q2（涨跌停缺失前收盘仍按不拦建模，本轮按决定不动）。

## LLM 客户端泄漏、K 线写失败与文档漂移（2026-12-14）

- **P1-q1**：`LlmClientRouter` 缓存满且条目都新鲜时直接返回新建客户端、从不关闭，
  每次漏一个 HttpClient/连接池。现在标记为临时客户端，调用/读取结束即 `close`；
  `LlmClientRouterTest` 覆盖“缓存满后 3 次调用关闭 3 个临时客户端、缓存不增长”。
- **P1-l3**：`QuoteBars.upsert` 把写异常吞成返回 0，0 在采集链里表示“全部去重/没有新数据”，
  磁盘满/库损坏被记成采集成功。新增 `DataWriteException` 并让写失败冒泡；
  `TencentFqKLineAdapter` / `TickFlowKLineAdapter` 不再吞写库异常，
  DataCollector/回填的失败路径因此生效。`DataWriteFailureTest` 覆盖抛错与正常计数。
- 文档漂移：`strategy-design` 的 aigu 放量下跌阈值改为 7%/2.5 倍均量、择时改为
  NEUTRAL、风格权重表补 AIGU 行；`AGENTS` 的对象存储说明改为 S3/PG（`agent.object.root`
  只属 local）、事务口径改为“可以 `db.transaction`，但保持短小”。

## 账户隔离残留与云端决策回填（2026-12-14）

- **P1-e1**：`DecisionLedgerTable.backfilledCount` 缺 `account_id` 过滤。local 每账户
  独立库时“碰巧”正确，cloud 共享 Postgres 会把其他账户的回填数算进来；已按账户过滤。
- **云端回填一直静默失败（新测试抓出）**：`decision_ledger.backfilled_at` 用
  `Instant.toString()` 绑定，Postgres 的 `TIMESTAMP` 拒绝 varchar（
  `column ... is of type timestamp but expression is of type character varying`），
  异常被 `LOG.debug` 吞掉 —— cloud 的决策回填从未落过结果。改为绑定
  `LocalDateTime`（与 `role_verdict` 一致）。
- `CommandAuditStore.complete/takeOver` 的更新补 `account_id`：共享库上不能只凭行
  id 改别人的审计行。
- `PostgresIntegrationTest` 新增两个用例：共享 Postgres 下 `backfilledCount` 按账户
  隔离、跨账户 `complete` 命中 0 行；前者同时覆盖回填时间戳写入。

## 会话租约泄漏修复（2026-12-14）

- `TurnRunner.run()` 在 `leases.tryStart` 成功后把**所有准备步骤**（turnId、recorder、
  可见历史、重建状态、工具台账、clearCancel、beginTurn、heartbeat.start）收进同一个
  try/finally：任一步抛异常仍会 `clearCancel` + `finish` 释放会话闸，local 内存租约
  不再因准备失败永久 BUSY。
- 正常路径保持原有发布顺序；执行段 finally 负责收尾，外层 finally 仅在未释放时兜底
  （best-effort 写失败态，不会重复写 endTurn/fail）。
- 新增 `TurnRunnerLeaseLeakTest`：可见历史读取失败、beginTurn 抛错、beginTurn 之后
  body 之前失败三种注入，均验证租约释放且下一次 run 可正常执行。

## 退款原子性与回调 claim TTL（2026-12-14）

- 新增 `BffAtomicRefundStore`：`beginRefundAndDebit` / `revertRefundAndCredit` 在
  `BffPostgresTopupStore` 内以单个 JDBC 事务完成“订单状态 + 钱包余额 + 流水”；
  扣款按 `refund-topup:<id>:<refundRef>`、回补按 `refund-revert:<refundRef>` 去重，
  余额不足整笔回滚且订单保持 PAID。
- `BffTopupService.refund()` 生产路径改走原子操作；渠道异常/非成功回滚原子且幂等；
  `completeRefund(FAILED)` 对已 PAID 幂等返回、REFUNDING 走原子回补；
  `reconcileRefunds()` 对 generic 无渠道可查的 REFUNDING 直接收尾为 REFUNDED。
- `resetRefund` 改为保留 `refund_ref`（只回 PAID、清 `refund_next_attempt_at`），
  晚到的 FAILED 回调仍能按退款号找到订单。
- **兼容旧崩溃行**：旧代码可能留下“REFUNDING 但钱包没扣”的存量订单。回补/generic
  收尾都先查 `refund-topup:<id>:<refundRef>` 扣款流水：没有扣款就不加钱；generic
  无扣款的 REFUNDING 只能回 PAID，绝不标 REFUNDED（`reconcileGenericRefund`）。
- `BffPostgresPaymentEventStore.claim` 增加 5 分钟 CLAIMED 接管窗口（原子改
  `received_at`）；新增 `purgeStaleClaimsBefore`，维护任务同时清理 7 天前的陈旧 CLAIMED。
- 新增/扩展 PG 测试：余额不足回滚、渠道失败原子回补与幂等、FAILED 回调重试、
  generic 崩溃收尾、claim TTL 接管与清理；既有退款/金额守卫/代理测试继续通过。

## SSE 账户隔离与 BFF 代理白名单（2026-12-14）

- `SseBroadcaster` 注册时绑定账户，广播按账户过滤（`broadcast(accountId, sse)`），
  另加只投单连接的 `send`；`SystemHandlers.SseStream` 用当前请求账户注册，
  `connected` 改为只发本连接 —— 多租户下不再“谁连上听全站”。
- `NotifyEvent` 增加 `accountId()`（null=全局）；诊断开始/完成/失败、价格预警由生产者
  （`AnalyseGraph`、`WatchScanner`）携带账户；`toSse()` 不输出 accountId。
- 新增 `BffProxyRoutes`：deny-by-default 白名单（97 allow / 9 deny），
  `BffHttpRouter` 在鉴权/限流后、mint 前校验；运维端点与未白名单路径统一 404，
  不得到达 Agent。`check-contracts.py` 校验白名单与 cloud-internal 契约一致。
- 新增 BFF 测试：拒绝的运维/未匹配路径 404 且假 Agent 零请求；白名单路径仍透传。
- `docs/bff-agent-chat-contract.md` 增加“代理白名单与运维端点”。

## 守卫 false-green 与 cwd 依赖修复（2026-12-13）

- `check-retired.sh` 不再 grep 旧模块名 glob（拆分后匹配 0 却报绿），统一扫描
  `jujin-engine/*/src/main`、`jujin-local/*/src/main`、`jujin-cloud/*/src/main`、
  `jujin-bff/src/main`；主源码目录/Java 文件/POM/表清单/ScheduledTasks 目标为空直接失败；
  `ScheduledTasks` 路径修正到 `engine-composition/.../scheduler`。
- `check-packages.sh`、`check-unused-deps.sh`、`check-pom-versions.py`、`check-format.py`
  从脚本自身位置解析 repo root（任意 cwd 行为一致），并对源码目录/文件数、模块 POM、
  外部依赖条数、git 文件清单做非零自检。
- 新增 `scripts/check-guard-cwd.sh`：从临时 cwd 用绝对路径跑真实守卫应通过，把脚本复制到
  无模块假 root 应失败；已接入根 `pom.xml` 的 verify。
- `docs/refactor-state.md` 守卫章节改为实际 11 道并补 cwd 自测说明。

## 信息获取证据卡片与 CI/测试提速（2026-12-11）

- `EvidenceLedger.promptBlock` 从会话 `evidence` 事件恢复跨轮 `[E#]` 证据卡片；
  `ChatPrompt` 三参重载把卡片放进动态区（静态 CORE 不变），补跨轮/坏数据/边界测试。
- 修复 Cloud smoke：`cloud-http` 的 runtime/llm 依赖改回 compile，`smoke-cloud.sh`
  改探 `/internal/v1/scheduler`；真实 CloudApp 冒烟通过。
- `KlineWindowBackfill` 的重试退避改为可注入，生产默认仍 1s/3s 线程睡眠；测试改用无等待，
  该类从 152.6s 降到 0.071s，全量测试约 320s → 161s。
- `smoke.yml` 对纯文档变更跳过；新增 CI 提速与 37 reactor 合并评估文档，结论为不合并。
- 更新信息获取设计、剩余收口清单和 CI 文档。

## 存储统计 JSON 端点与 API 契约首域收紧（2026-12-11）

- 新增 `GET /internal/v1/metrics/storage`：返回完整存储统计 JSON（dataset/分区/对象存储/
  archive/corrupt/oversized），供外部运维客户端做面板；Cloud 不托管 UI。
- 新增 `CloudStorageStatsView` 与字段映射测试；不丢 Snapshot 中的 archive、对象审计字段。
- `scripts/gen-cloud-contract.py` 为 storage stats 生成命名嵌套 schema，cloud 契约 106 ops；
  其余端点仍保持通用 object，按域渐进收紧。
- 更新多副本矩阵、API 契约说明和剩余清单。

## data-backfill cloud 边界核对（2026-12-11）

- CloudRunner 当前只注册 diagnosis，data-backfill 没有 cloud handler；
  版本化公共数据面在启用 cloud 回填前不适用，本地回填继续使用本地数据面。
- 更新多副本矩阵和剩余清单，避免把未启用的 cloud 能力列为待做。

## factor archive 清理/分区滚动核对（2026-12-11）

- 本地 `FactorArchiver` 已有按年归档、manifest 原子更新、行数/样本校验和活动库清理；
- cloud `CloudDataRetention` 动态遍历 `factor.archive.*`，同时清理 factor/tech 两张表，
  `CloudDataRetentionTest#cleansDynamicFactorArchiveDatasetWithTwoTables` 覆盖；
- 多副本矩阵和剩余清单已更新，该项不再列为待做。

## quote universe 在线写/分区滚动核对（2026-12-11）

- 核对确认已有实现：`CloudDataRefresh` 写 bars 后由 `CloudDerivedDataRefresher`
  补 `cloud_daily_universe`；`PostgresKlineWriter` 写入前按年 `ensureYear`，
  `CloudBarPartitionManager` 幂等创建 `cloud_bars_yYYYY`，default 只作兜底。
- 对应测试已覆盖：`CloudDerivedDataRefresherTest`（universe 派生/标记继承）、
  `CloudBarPartitionManagerTest`、`CloudBarPartitionMigratorTest`、
  `CloudDataRefreshTest`（刷新触发派生 schedule）。
- 多副本矩阵与剩余清单已更新；该项不再列为待做。

## 事件盯盘 pending 队列持久化（2026-12-11）

- `WatchService` 启动时从 `watch_event` + `watch_review.eventIds` 恢复未复核事件，
  `WatchScanner.scan()` 调用 `resumePending()` 并安排合并窗口后的 flush；不新增表。
- 已复核/每日上限跳过的事件不会重排；复核中崩溃未写 review 的事件按 at-least-once
  恢复。损坏的 `watch_event` 跳过，不影响启动。
- 新增 `WatchEvent.fromMap`、重启恢复测试和 `toMap/fromMap` 往返测试；更新
  `docs/event-driven-watch.md`。

## 剩余收口项清单归档（2026-12-11）

- 新增 `docs/remaining-closeout-2026-12-11.md`：按 P0 外部阻塞、P1 生产验收、
  P2 内部工程、P2/P3 暂不适用/等待分级，记录状态、前置条件和建议推进顺序。
- 明确当前没有不依赖外部条件或行为批准的 P0/P1 代码项；Cloud 回测/批量评分等
  cloud handler 未启用，checkpoint/lease 暂不适用。

## Cloud 诊断性能线收尾（2026-12-11）

- 明确 Cloud full 功能已真实跑通（历史 546s / HTTP 200 / 最终 result），性能优化
  不在当前里程碑执行。
- 现状、历史基线、复测配方和后续行为批准门禁保留在
  `docs/cloud-diagnosis-performance-baseline-2026-12-11.md`；后续需先跑 3 次同条件复测。
- 本条不再作为当前阻塞项；不改诊断行为。

## Cloud 诊断性能现状基线（2026-12-11）

- 整理历史 Cloud full 基线 546s、慢样本 649–654s，以及 R63 阶段耗时
  （manager 92s、多空 153s、风险 116s）；风险三立场已并行。
- 记录当前环境限制：本机 LLM 8000 未监听、Cloud 市场数据 schema 不存在，因此没有
  今天的新 Cloud 样本；不伪造耗时。
- 给出 3 次同条件复测配方、行为批准目标和候选优化/回滚门禁；见
  `docs/cloud-diagnosis-performance-baseline-2026-12-11.md`。

## 迁移窗口提前关闭（2026-12-11）

- 用户决定提前关闭 2026-12-31 数据迁移窗口。删除运行时自动迁移：目录布局、
  自选/预警/持仓、诊断/记忆/节点、文档/报告旧索引、旧账本、云端旧会话 JSONL、
  旧画像风格兼容；保留 schema 迁移、离线工具和 fail-closed 守卫。
- `check-retired.sh` 从日期门改为静态防复活断言（`LayoutMigration` / `migrateLegacy`
  / `LegacyAccountMigration` / `ContentLegacyMigration`）。
- 全量测试 3224 passed / 0 failed / 10 skipped，verify 通过。
- 生产备份和真实旧部署离线迁移演练仍需在升级旧数据前执行。

## 多副本矩阵校正：cloud 只注册 diagnosis（2026-12-11）

- 修正 `docs/multi-replica-state.md`：CloudRunner 实际只注册
  `DiagnosisCloudJobHandler`；回测、批量评分、预计算、数据回填虽有
  `PostgresJobStore`/`cloud_run_job` schema，但没有 CloudJobHandler/cloud 执行路由。
- 明确 cloud 回测 checkpoint 暂不适用；若将来启用 cloud 回测，需先加
  `BacktestCloudJobHandler`、注册、API/tool，再补幂等 checkpoint 与测试。

## 压测与故障演练结果（2026-12-11）

- factor archive 1M 行导入 37.6s、26,610.6 rows/s；quote SQLite 100k 行
  1.47s、68,027.2 rows/s；文件对象存储 10k×256KB/8 线程 65.1 MB/s，
  audit healthy。
- WorkerLeaseTakeoverTest（同 JVM 三连接）通过；多进程 Worker 崩溃接管已由
  `WorkerProcessTakeoverTest` 用独立 JVM 覆盖（见后续条目）。结果写入
  `docs/scale-testing.md`。

## 文档：迁移窗口关闭清单（2026-12-11）

- 新增 `docs/migration-window-closeout-2026-12-31.md`：运行时迁移删除范围、必须保留的
  schema/离线工具/fail-closed 守卫、分批执行顺序、`check-retired.sh` 防复活改造和验收命令。
- 明确 2026-12-31 前不删除运行时迁移；关闭前需备份、旧数据离线迁移演练和旧布局拒绝测试。

## 会话 events SSE 的 Nginx 策略（2026-12-11）

- 为 `GET /bff/v1/sessions/{id}/events` 增加独立 Nginx location：不缓冲、不缓存、
  gzip off、3600s 超时、`proxy_next_upstream off`、`X-Accel-Buffering: no`；
  普通 `/bff/v1/` 行为不变。
- 多副本公开入口同步；smoke 增加 events 路径的 200/事件流/no-buffer/非 SPA 断言。

## 审计残留收口：/readyz 缓存与 Webhook 失败脱敏（2026-12-11）

- `BffPostgresReadiness` 增加 1 秒结果缓存，`/readyz` 高频探针不再每次新建 PostgreSQL
  连接，同时保留失败 503 语义；新增缓存 TTL/异常测试。
- Webhook 失败 detail 统一脱敏：厂商 `errmsg/msg`、非 2xx body、异常消息中的
  `key/token/secret` 等参数值替换为 `***`，避免凭据落库；新增回归测试。
- 这两项关闭 reviewer 在 `nginx-webhook-acceptance-2026-12-11.md` 中留下的
  非阻断残留。

## 文档：真实支付账号联调待办清单（2026-12-11）

- `docs/payment-real-account-integration.md` 增加可勾选的待办清单：支付宝/微信
  所需凭据、公网 HTTPS/回调入口、测试付款人、支付与退款的验证步骤、留证要求。
- 明确有效商户凭据成功投递是 P0 完成条件，本地签名桩/无效 token 不能替代。

## 支付回调金额与渠道身份校验（2026-12-11）

- 渠道回调入账前强制比对金额：新增
  `BffTopupService.markPaid(topupId, providerRef, notifiedAmount)`，PENDING 订单的
  通知金额必须与订单金额 `compareTo == 0`，否则 `400 PAYMENT_AMOUNT_MISMATCH`，
  订单保持 PENDING、钱包不变；`BffHttpRouter` 的 provider 回调传
  `Notification.amount()`，generic 回调仍走兼容的二参重载。
- 渠道身份：支付宝通知验签后校验 `app_id` 与 `BFF_ALIPAY_APP_ID` 一致，否则
  `401 ALIPAY_APP_ID_MISMATCH`；微信通知验签/解密后校验 `mchid`/`appid`，
  否则 `401 WECHAT_MERCHANT_MISMATCH`（缺失按不一致处理，fail-closed）。
- 测试：`BffAlipayCallbackTest` 增加“签名正确但 app_id 错误/金额不符 → 400 failure、
  钱包不变、订单仍 PENDING”；新增服务层金额守卫测试与微信身份判定单测。
- 真实商户凭据/公网回调地址仍缺，真实联调未完成。

## local_dist 启停 PID 自愈（2026-12-11）

- 修复手动 `java -jar` 或旧 pid 文件导致 `stop` 对不上进程的问题：启动器优先用
  合法 PID，其次按监听端口/`jujin-agent.jar` 进程名发现实际 Agent，并回写 PID；
  `stop`/`status` 同时清理过期 pid/port 文件。
- 更新 `bin/jujin-agent.sh` 与 `scripts/build-local-dist.sh` 源模板，重新生成的
  `local_dist/bin/jujin-agent.sh` 已同步；无进程时停止会清理 stale 状态。

## 多进程 Worker 崩溃接管测试（2026-12-11）

- 新增 `WorkerProcessMain`（test helper）与 `WorkerProcessTakeoverTest`：用两个独立
  JVM 共享同一 PostgreSQL schema，worker-a 领取任务后 `Runtime.halt(0)` 模拟真实崩溃，
  租约过期后 worker-b 接管并 heartbeat/complete。
- 断言真实子进程路径：attempts=1 → 崩溃留下 LEASED 租约 → 接管 attempts=2 →
  最终 `DONE` 且 lease_owner 清空；子进程 classpath 用 `surefire.test.class.path`，
  超时强制清理。
- 本机 `jujin8` 临时 schema 实跑通过（1 test，4.878s），schema 与子进程均已清理；
  `docs/scale-testing.md` 多进程项从“待补”改为已覆盖。

## 生产 Nginx 入口切 /bff/v1 + Webhook ACK 判定（2026-12-11）

- Nginx 对外路径统一 `/bff/v1/`：聊天 SSE 为 `POST /bff/v1/chat/stream`（不缓冲、
  不缓存、gzip off、长超时、`proxy_next_upstream off`、`x-accel-buffering: no`），
  普通 API 与支付回调走 `/bff/v1/` 前缀；旧 `/v1/`、`/v1` 固定 404，不再代理。
- 探针收口：`/healthz`、`/readyz`、`/meta` 直连 BFF；`/readyz` 加边缘限流
  （`2r/s`、`burst=5 nodelay`）；`/meta/health`、`/internal`、`/bff/v1` 前缀固定 404，
  不再落到 SPA 返回 200 HTML。
- HTTP/2 统一用 `listen 443 ssl http2;`，nginx 1.24 与 1.25+ 都可装载（1.25.1+
  会提示 deprecated，属预期）。
- `scripts/smoke-nginx.sh` 增强：断言探针 stub 特征 body、支付回调 204、
  HTTP/2 协商、SSE 分帧到达；`deploy/multi-replica` 的 front Nginx 同步路径与探针限流。
- Webhook 告警判定（`BffWebhookAlertSender`）纳入本轮：按厂商解析 ACK
  （企业微信/钉钉 `errcode`、飞书 `code`），2xx 但厂商语义失败仍判失败；
  URL 协议/主机与钉钉签名路径显式校验，失败 detail 不再泄露 URL query/path；
  支持 `BFF_ALERT_WEBHOOK_VENDOR` 覆盖厂商识别，避免“HTTP 200 即成功”的误判。
- 真实外部 HTTPS + HMAC、三家用无效 token 的真实 200+errcode 错误均已验证；
  有效企业凭据成功投递仍待验收。详见
  `docs/nginx-webhook-acceptance-2026-12-11.md`。

## BFF 退款人工对账入口（2026-12-11）

- 新增内部密钥保护的 `POST /bff/v1/payments/refunds/reconcile`：按 topupId 或
  refundRef 查询渠道退款状态；渠道查询不可用时可由运营显式确认 SUCCESS/FAILED。
- 查询保持 PROCESSING 不覆盖；FAILED 复用回调的钱包退回逻辑；端点未配置/错误密钥
  分别返回 503/401。
- 新增服务测试与 HTTP 路由测试；记录见 `docs/bff-refund-reconcile.md`。

## BFF 回调事件保留策略（2026-12-11）

- `bff_payment_event` 增加已处理事件清理：默认 90 天，只删 `PROCESSED`，
  保留 `CLAIMED`；`BFF_PAYMENT_EVENT_RETENTION_DAYS=0` 关闭。
- 后台 cleanup 日志新增 `paymentEventsPurged`；新增 store 清理测试。

## 上下文压缩真实长会话评测（2026-12-11）

- 从本机真实会话导出 3 条长会话（main 226 条/26910 字符、watch 129 条/112526、
  verify-drawdown 39 条/23871），替换只有 1 条的旧真实语料。
- P0 轮内压缩 18/18 通过（合成 15 + 真实 3）；P1 跨轮摘要用本机 Qwen4
  9/9 通过（约 242s），基线从 6 抬到 9。
- 仍未到 12 条统计触发线，结论是小规模真实基线；记录见
  `docs/context-compression-eval-2026-12-11.md`。

## 新 BFF V9 唯一基线（2026-12-11）

- 删除 V1–V8 迁移文件，`V9__baseline.sql` 合并完整 schema，`migrations.txt` 只保留 V9。
- `BffPostgres` 支持空 schema/V5 数据/旧 V9 三种升级；V9 认领新 checksum 不重放，
  V1–V8 历史账本行清理；旧 `_migrations` schema 明确拒绝。
- 三种场景实跑通过：V5 数据登录+充值回调、旧 V9 数据保留、空 schema 9 表。
- 记录见 `docs/bff-v9-baseline-2026-12-11.md`。

## 新 BFF V5→V9 带数据迁移（2026-12-11）

- 在保留 1 个用户 / 5 条 PENDING 账单的 V5 schema 上启动真实 BFF，自动应用
  V6–V9；schema 版本 9/9，原有数据保留。
- 验证 BFF 健康检查、登录、钱包、创建充值单和 generic 支付回调入账
  （5.00 CNY），临时验证用户/充值数据已清理。
- 按要求不做回滚；记录见 `docs/bff-v5-v9-data-migration-2026-12-11.md`。

## 文档：真实支付账号联调清单（2026-12-11）

- 新增 `docs/payment-real-account-integration.md`：支付宝沙箱/微信商户凭据、
  公网回调、验收场景和真实联调前的金额/渠道身份校验项。
- `docs/refactor-state.md` 增加生产/联调收口项；架构剩余验证更新，移除已完成的
  新 BFF E2E 条目。

## 支付宝本地签名桩联调（2026-12-11）

- 新增 `BffAlipayCallbackTest`：用官方 Alipay SDK 生成 RSA2 签名通知，真实 BFF +
  PostgreSQL 验签、充值入账、重复通知幂等、篡改拒绝。
- 新增 `BffAlipayProviderTest`：退款请求字段和 SDK 成功/失败映射。
- 本机缺少沙箱/商户凭据和公网回调地址，真实支付宝/微信网关联调仍未完成；
  记录见 `docs/payment-alipay-signature-test-2026-12-11.md`。

## 聊天 usage 结算收口（2026-12-11）

- 用带 usage 的 OpenAI 兼容桩复跑新 BFF + Cloud + PostgreSQL：`turn_end.usage`
  输入 100/输出 20，`turn_end.billing=0.00014000 CNY`，BFF 账单 SETTLED，钱包
  10.00000000 → 9.99986000。
- 修复 BFF SSE 结算竞态：BffProxy 在向下游发送 EOF **之前**调用 `settleTurn`，
  客户端读到流结束后立即查询即可看到已结算。
- 新增 `BffProxyTest#streamBillingIsSettledBeforeTheClientSeesEof`。

## 新 BFF/Cloud 真实进程 E2E（2026-12-11）

- 新 BFF `:18180` + Cloud Agent `:18182` + PostgreSQL 临时 schema + Qwen4 跑通：
  登录、`/bff/v1/chat/stream` SSE（完整 turn_end）、充值支付回调入账、充值原路退款。
- Qwen4 本次未返回 usage，聊天轮未产生可扣账单；充值/退款余额链路已验证。
- 详见 `docs/bff-cloud-e2e-2026-12-11.md`。

## BFF external Topup 契约与架构文档同步（2026-12-11）

- `external-app.openapi.json` 的 `Topup` 补齐 `provider/channel/payUrl/refundRef/refundedAt`
  与 `REFUNDING/REFUNDED` 状态；创建充值支持 `provider/channel` 字段。
- `BffContractConformanceTest` 增加这些字段的存在性断言，防止实现再次领先契约。
- `docs/architecture.md` 更新为新 BFF `/bff/v1/chat/stream`、充值/支付/退款/告警和
  BFF 支付状态机；`docs/bff-agent-chat-contract.md` 同步公开代理路径。

## 微信退款回调幂等与重放保护（2026-12-11）

- 新增 `V9__payment_callback_event.sql`：`provider + event_id` 持久化回调事件账本，
  CLAIMED 处理中不重复执行，PROCESSED 重复回调直接成功返回。
- 微信退款回调校验 `Wechatpay-Timestamp` 重放窗口（默认 300 秒）；缺失/超窗 401。
- 处理失败释放 claim，允许微信按官方重试；成功后标记 PROCESSED。
- 新增 `BffPaymentEventStoreTest` 与 `BffCallbackGuardTest`。

## 微信退款状态回查与后台对账（2026-12-11）

- 充值订单 `REFUNDING` 增加回查元数据：`refund_attempts/refund_next_attempt_at`；
  `V8` 迁移同步。
- 后台对账调用微信 `RefundService.queryByOutRefundNo` 主动回查退款；
  SUCCESS 推进 REFUNDED，FAILED 退回钱包并恢复 PAID，PROCESSING 按退避继续。
- 新增 `BffTopupRefundReconcileTest`，覆盖 PROCESSING -> 查询 SUCCESS 的状态机推进。

## 充值订单原路退款与状态机（2026-12-11）

- 新 BFF 增加 `V8__topup_refund.sql`：充值订单状态扩展
  `PENDING/PAID/REFUNDING/REFUNDED/FAILED/CANCELLED`，记录 `refund_ref/refunded_at`。
- 新增 `POST /bff/v1/wallet/topups/{topupId}/refund`：已支付订单按渠道原路退款；
  同步成功直接 REFUNDED，渠道处理中停 REFUNDING；余额不足 409，重复调用幂等。
- 微信异步退款回调 `POST /bff/v1/payments/refund/callback/{provider}`：
  SUCCESS 推进 REFUNDED，FAILED 退回钱包并回退 PAID。
- 外部契约、状态机测试和 README 同步；BFF 测试覆盖充值退款幂等。

## 新 BFF 收口旧 BFF 能力（2026-12-11）

- 旧独立 BFF 归档到 `/Users/dzb/Projects/_archive/jujin-bff-2026-12-11`，
  未提交改动保存为 `jujin-bff-uncommitted-2026-12-11.patch`；V7 仅保留在归档。
- 新 BFF 增加账单超时告警：V6 迁移（TIMEOUT/alert 状态字段与索引）、
  `BffBillAlertService`/Webhook、维护器超时转 TIMEOUT 并退避投递。
- 新 BFF 接入微信支付 API v3 与支付宝当面付：V7 迁移（topup provider/channel/payUrl）、
  渠道下单、`/bff/v1/payments/callback/{provider}` 验签回调；generic HMAC 回调保留。
- BFF 测试新增超时告警、未配置告警、渠道未配置等覆盖；合同/迁移测试同步。

## BFF V7 迁移演练（2026-12-11）

- 在隔离 PostgreSQL schema 上执行独立 BFF 的 V1–V6 → V7：23KB pg_dump 备份、
  V7 双重执行、旧表删除/告警字段/历史行保留检查、备份恢复均通过；
  `BffChatProxyTest` 7 例与 `LegacyBillingRetiredTest` 1 例通过。
- 同时确认合入 agent 的新 BFF schema 不含旧计费表，V7 只适用于独立 BFF。
  详见 `docs/bff-v7-rehearsal-2026-12-11.md`。

## 运行手册 -pl 路径守卫（2026-12-11）

- `scripts/check-docs.py` 新增模块路径校验：扫描 README/AGENTS/ROADMAP、活跃 docs、
  scripts 与 GitHub workflows 中的 `mvn -pl`，路径没有对应 `pom.xml` 直接失败。
- 修复/确认当前所有活跃运行手册路径，拆分模块后不会再出现“命令一执行就找不到模块”。

## BFF CORS 保持关闭确认（2026-12-11）

- BFF 是 API-only，当前没有独立域名浏览器客户端；不开启 CORS，普通响应与
  `OPTIONS` 预检都不返回 `Access-Control-Allow-*`。新增 `BffCorsTest` 钉住该边界。
- 未来出现独立浏览器客户端时，再引入显式 origin allowlist 与 token 策略，
  不提前开放任意 Origin。

## cloud site config 边界确认（2026-12-11）

- cloud 不提供用户自定义站点：没有 `/api/sites` 路由与用户配置持久化，只保留内置
  站点（当前 Bing）；新增 `CloudSiteConfigTest` 钉住“列表全为 builtin、保存明确失败”。
- 外部客户端明确需要自定义站点时再新增 `SiteRepository` 实现与路由；当前不预留空壳。

## HTTP handler 域测试补齐（2026-12-11）

- `engine-http-handlers` 增加 `HttpExchangeStub`，以真实 handler + 轻量 exchange
  覆盖角色目录、告警/自选、批量状态/停止、预计算 reset、历史参数校验、指标、
  LLM 健康检查与数据源非法参数。
- 复杂回测/诊断/内容导出路由继续由 local-http 集成测试覆盖；本轮不改变包结构。

## D14 缓存逻辑版本、真实 A/B 与多进程压测（2026-12-10）

- `FactorStorePort` 新增 `dataVersion()`：local `PrecomputedFactorStore` 用
  因子/技术指标（v2 与旧 JSON）行数、最新 as-of、`MAX(computed_at)` 与归档行数；
  cloud `PostgresFactorStore` 用 active ingest/legacy 统计。`ScoringSignalProvider`
  的缓存键改为逻辑数据版本 + 板块签名，格式升到 `v4`，不再读公开库 mtime。
- 真实 `momentum` 回测（2026-06-15..2026-07-10）：冷跑 67.4s，紧接热跑 7.5s；
  `touch` 数据文件后仍 8.9s 命中；三次 `metrics/records/trades` 一致。
- 新增 checkpoint 回归：真实 SQLite WAL 执行 `wal_checkpoint(TRUNCATE)` 并修改主库
  mtime 后，同内容仍命中；逻辑版本变化则必须失效。
- 新增 4 独立 JVM × 100 轮 × 500 条多进程压测，验证原子写读无半截 JSONL。

## 分析师组合化收口（2026-12-10）

- 删除 `AnalystBase` 模板基类与 `AnalystPreSearch` 中间层：7 个分析师不再继承，
  改为实现 `AnalystHooks`（角色数据/LLM hooks），由 `AnalystSupport` 组合
  `AnalystRuntime` 执行 analyze/ask。执行状态、预算/重试、模型指纹仍然只在运行时，
  但不再通过模板方法或基类字段泄漏到分析师实例。
- `AnalystData` 承接无状态数据/输出工具（`filterByCode`、`budget`、`formatItem`、
  `anchor`、`stylePreface`、`transientError` 等）；`PreSearchSupport` 承接预搜索，
  不再需要“继承获得 callLlm”。
- 测试桩同步改为组合（`TestAnalyst` / 直接的 `Analyst` 假实现），
  `AnalystBudgetTest`、`RefusalRetryTest`、`AnalystModelKeyTest`、`AgentDiagnosisTest`
  仍覆盖预算超时、拒答、模型键与 agent 咨询语义。

## cloud 启动依赖、重写回答作废与接地舍入（2026-12-10）

- **cloud 依赖了本地 SQLite（真实缺陷）**：`freeway-db` 用
  `META-INF/services/com.jujin.freeway.ioc.ModuleEx` 声明 `DbModule`，classpath
  自动发现把它带进 cloud 组合 —— 启动时按数据根建 `reference.db`，把 `sqlite-jdbc`
  变成 cloud 的运行期依赖（缺驱动时 `CloudApp`/`CloudRunnerApp` 直接起不来）。
  cloud 没有任何服务注入框架 `Database`（持久化全走 `CloudDatabase` 的 PG 连接池），
  所以修复是**去掉 `CloudModules` 里的 `DbModule`，并让入口关闭自动发现**：
  `CloudModules.app(...)` 统一 `autoDiscovery(false)`，`CloudApp`/`CloudRunnerApp`
  与组合测试都走它；`cloud-core` 去掉 sqlite 驱动，`cloud-http`/`cloud-runner`
  去掉不再使用的 `freeway-boot` 直接依赖（改由 cloud-core 提供）。验证：cloud
  运行期 classpath 无 sqlite，启动后数据根为空、模块表里没有 `DbModule`，SSE 对话与
  7 个工具正常。
- **重写回答在客户端并排显示**：缺证据 → 强制补工具 → 重写结论这条路径上，
  第一段正文已经推给客户端，而循环只是把它从 transcript 移除。云端实测一次回答
  出现两段并列结论。修复：新增会话事件 `answer_retracted`（TEXT 组），
  `AgentLoop` 在强制补工具前发出，`ChatStreamEncoder` 关块并转发
  `answer_retracted`，Web/TUI 据此清空（终端打印分隔行，已打印内容无法擦除）；
  `forcedFollowUpRetractsStreamedAnswerFirst` / `answerRetractionClosesBlockAndTellsClientToClear` 覆盖。
- **接地误报（舍入）**：回答写「营收 4421 亿元」而工具给 4421.37 亿元被判成无出处。
  现在整数写法可匹配证据里的同值小数（四舍五入/截断，小数部分 ≤0.5）；
  比对改用文本集合而不是 240 项数值列表 —— 60 日 K 线会把数值上限撑满，
  排在后面的新闻金额（6618.07 万元）就比不到了。

## 会话事件顺序、TUI 回放与 local 管线修复（2026-12-09）

- 根因一：`SessionHub` 先注册订阅者再回放历史，回放过程中产生的直播事件会先入队，
  旧历史随后才到；客户端先看到新 turn 的 user 消息，再把旧正文/旧 finished 当成本轮。
  修复：回放期间暂存直播事件，回放结束后按 seq 合并；重叠判断按**实际回放过的 seq 集合**，
  不能用“≤ 回放最大 seq”，否则 seq 分配/落盘乱序时会静默丢事件；
  `SessionHubTest` 覆盖“回放中插入新事件”和“较小 seq 的直播事件不丢”。
- **seq 分配与落盘原子化**：`SessionStore.appendNext` 在同一临界区完成
  seq 分配、构造、落盘、广播；`SessionRecorder` 全部事件改走该入口，
  `SessionRecorderOrderTest` 覆盖双 recorder 并发写/广播顺序。此前
  A 拿 100、B 拿 101、B 先写时，SSE 会先发 101，断线按 101 续传会永久漏掉 100。
- 根因二：TUI 只在开闸前调用 `TurnGate.accept`，开闸后不再按 turnId/提交时间过滤。
  修复：开闸后仍逐帧过滤，并增加开闸 seq 下界；`TuiReplayOrderTest` 覆盖
  旧帧跟在新 user 消息之后的场景。
- TUI `finished` 的 3 秒兜底线程增加 ask 流水号，旧轮兜底不能停掉下一轮；
  状态栏把回填进度标为“回填 N%”，不再把“数据 0%”误当成行情覆盖度。
- **HITL 与队列**：待审批期间 `TurnQueueDrain` 不再执行下一条排队消息
  （审批恢复后由 `TurnFactory.drainAsync` 续跑）；同步/单请求流占着
  `TurnRunner` 租约时，异步提交先入队而不是受理后静默丢失
  （`submitWhileSyncTurnHoldsLeaseIsQueued` / `queuedTurnDoesNotRunWhileApprovalIsPending`）。
- **过期证据告警去重**：`TurnExecution.withApprovals/withContextSource/withBilling`
  共享同一个 `TurnFreshnessAlerts`，不再每轮新建导致同一 evidenceId 反复告警。
- **指数 K 线单位**：腾讯指数 K 线的 volume 是市场成交量（股），OHLC 是指数点位，
  “点位×成交量”不是成交额。`TencentFqKLine` 增加 `index` 标记，指数 amount 返回不可用；
  `get_market_overview` / `get_price_history` 不再展示伪造的指数成交额，成交额改由
  `get_daily_briefing` / 行情快照提供；`KlineReadPort.latestDateIndex` 让指数
  最新日期读 `is_index=1` 行集（000001 不再借用平安银行日期）。
  批量报价对 `SH600519` / `0700.HK` 等写法先规范化，避免取到了却报“缺少报价”。
- **事件落盘失败不再被吞**：`SessionRepository.appendEvent` / `SessionStorePort.append`
  返回持久化结果；`SessionStore.append` 失败时撤销 `seenSeq`、不刷新进度/元数据；
  `appendNext` 失败不广播并抛出给 `SessionRecorder`（WARN，不拖垮对话）。
  `SessionStoreAppendFailureTest` 覆盖失败后同 seq 可重试、未落盘事件不广播。
- **队列 claim 并发**：同一会话已有未结凭证时 `TurnQueue.claim` 不再覆盖，
  第二条留在队列；旧凭证只能在 `restore`/`clear` 后作废。`TurnQueueClaimTest` 覆盖。
- **rewind 保留并修正 SSE 投影**：`eventsAfter` 现在走 `visibleEvents`，
  `/rewind` 之后 SSE 回放不会再把被隐藏的消息推给客户端；rewind 仍保留
  （Web 消息重问入口、TUI `/rewind`、cloud internal 契约都在用）。
- **BFF 单请求流**：`ChatStreamQueue` 等 SSE 订阅成功后才启动 turn，
  下游不消费时缓冲上限 1024 条并显式失败，避免无人消费时无限堆事件、跑完整轮。
- **继续发送可反馈**：`/continue` 在 async 池无可用槽时返回 429（队列已恢复但未启动），
  TUI 不再打印“已继续发送”；`TuiQueueFollow` 同样走该错误。
- **TUI 事件游标**：每会话记录已消费的最大 seq，后续 ask 从游标续传，
  不再每次从 seq 0 回放整段历史；`/use` 切换会话游标互不串。
- **会话列表轻量摘要**：`SessionRepository.summary` 让列表页只统计行数、
  文件 mtime 和最后一个 `turn_state`，不再为每个会话多次全量 JSON 解析；
  `visible` 只读 meta，`awaitingSinceMs` 正常会话走摘要，只有 rewind 会话回落到
  可见投影。
- **审批恢复流可关闭**：`SessionEventClient.StreamControl` 关闭底层 HTTP body，
  真正唤醒阻塞的 `readLine`；`TuiApprovalController` 在 2 秒超时/决策失败/响应为空时
  关闭 follower，避免审批恢复流线程挂在空流上。`SessionEventClientControlTest` 覆盖。
- **HealthCheck 双绑定 WARN**：应用自定义 `HealthCheck` 增加显式 `id("analysis")`，
  类型注入仍由 `.primary()` 选中；BindingIndex 对带显式 id 的多绑定只记 INFO，
  启动日志不再出现 “requires one .primary() or injection by id” WARN。
- **指数成交量口径重导**：腾讯指数 K 线 volume 是股，本地 bars 约定手；
  `TencentFqKLine` 对 index 行 `volume()/100`，新增 `V102__index_volume_lots.sql`
  把历史 `is_index=1` 行 ÷100，并清零“点位×成交量”伪造成交额，写入
  `app_meta.volume_unit=lot`。真实库已备份后迁移：31,790 行指数日线，
  最新 000001=4,346,979 手；个股行不动。
- **Cloud 指数同口径迁移**：新增 `cloud/V39__index_volume_lots.sql`，对
  `cloud_bars` 所有 ingest 的 `is_index=1` 行做同样 ÷100/amt=0，并写
  `cloud_data_meta.volume_unit=lot`；`QuoteSqliteImporter` 读取源 SQLite
  `app_meta.volume_unit`，旧源按股归一、新源保持手。cloud L0 的成交量规则
  改为只校验 `is_index=0`（指数无真实成交额）。真实 `jujin8` 已备份指数行
  CSV 后迁移 31,769 行，active ingest 5666 最新 000001=5,388,907 手。
- **指数 amt 校验**：新增共享 L0 规则 `INDEX_AMOUNT_UNAVAILABLE`，local/cloud
  都要求 `is_index=1` 的 `amt=0`；`CloudDataAuditApp --repair-index-amount`
  可重算并输出非零计数。真实 cloud 复算结果：31,769 行、`amount_nonzero=0`、
  `repaired=0`；local 31,790 行同样全零。
- **light 诊断被 full-only join 误判失败**：`mode_gate_1/3` 跳过的 full 分支中，
  flow engine 会把 `post_debate_join` 等 inclusive join 记为 dead end；light 路径
  已产出 PM 决策时，`AnalyseGraph` 忽略这些 inactive 分支的 dead end（full 模式
  仍严格）。`AnalyseGraphDeadEndTest` 覆盖；否则对话工具会收到失败并只回
  “稍后重试/补充画像”，而不是诊断结论。
- **行情/估值口径收敛**：`get_quotes` 输出当前快照的 PE(TTM)（优先 TTM EPS）、
  静态 PE、TTM EPS、总市值和数据时间；`get_fundamentals` 由前三季/半年报累计值
  直接反推单季营收、净利、毛利率、净利率，避免把“只有累计数”误说成无法复核；`get_profile` 增加通用决策阈值（单票 10%、首笔 1/3、安全边际 30%、
  单季毛利率失效线 19%、修复关注线 20%、税负转嫁 50%），并标明为策略默认值、不是行情/财报数据。`AgentLoop` 增加硬约束：最终回答出现止损/前低、策略阈值或单季财务数字而本轮缺
  `get_price_history` / `get_profile` / `get_fundamentals` 时，强制补一轮工具提示，
  让模型重写结论；`AgentLoopTest` 覆盖单工具与三工具批次。 `NumberGrounding` 现在允许由两个工具值精确差/比得到的百分比（如止损距离
  2.5%、阈值距离 1.69%）；`get_profile` 增加政策口径（消费税 4%、出口退税取消），
  `get_price_history` 的统计价格统一两位小数，避免格式化造成 grounding 误报。`get_valuation` 增加 percentile 结构化 sidecar；`get_fundamentals` 增加
  revenueYoy/netProfitYoy/毛利率等结构化字段和单季反推；提示词要求本轮引用对应工具，
  不再复用历史上下文。`get_price_history` 输出近 5/20/60 交易日收盘收益、
  区间最高价/最高收盘、盘中/收盘最大回撤和当前回撤，并在最新日 K 与实时快照冲突时
  用同日快照覆盖展示且保留 K 线原值说明。`get_valuation` 明确标注“总市值（估值日）”，
  未分类个股提示不得套用其他板块中位数。`sector_trend` / `sector_overview` 把超额
  标成“板块-全市场”，并提示对齐结束日。提示词同步禁止把估值日 PE/市值当现价、
  把板块-全市场超额当个股-板块超额、或用最高价与某日低点手算回撤。
- JLine 历史文件权限统一收成 `600`，启动时不再打印 "accessible by other users" WARN。
- 已重建 `local_dist` 并以 `JJ_DATA=/Users/dzb/Projects/jujin-agent-data/data` 重启 8081 验证；
  `engine-market` 的 `TencentFqKLineClientTest` 属 `network` 标签，本机外网不可达时
  `mvn verify` 会失败，与本次改动无关。

## Freeway 2.0.3 升级（2026-12-10）

- 根 POM、engine/local/cloud 父 POM 与 `freeway.version` 从 2.0.1 升到 2.0.3；
  README、AGENTS、部署文档同步。
- 2.0.3 对现有 Route/RuntimeHook/Flow/Db/IoC 代码保持二进制兼容，无需改业务源码；
  clean compile 与全量 `mvn verify`（排除 network 测试）通过。
- local_dist 重新打包，运行时依赖树确认 `freeway-ioc/http/flow:2.0.3`，8081 健康检查通过。

## v0.2.0 架构重构基线（2026-12-08）

- Maven / WebUI / 契约 / 文档版本统一升级到 `0.2.0`；
- 完成 engine/local/cloud/bff 四层架构收敛，main source split package 清零；
- cloud-core/store 按 object/session/job/scheduler/market/account/diagnosis 拆域；
- engine account/ledger/scheduler/market/quant/cloud 入口完成 model/port/service 归位；
- engine-http-handlers 按 analysis/market/metrics/content/profile/runtime/ledger 分包；
- 新增 `scripts/check-split-packages.py`，把 main source split package 零容忍纳入 verify；
- 清理重复测试资产、修复旧 storage.db 守卫、归档已完成审计文档；
- 全量 clean coverage verify、WebUI build、契约和文档守卫通过。

## 职责边界清理与契约重建（2026-12-07）

- 清理 48 个源码空目录；Phase 0/旧架构/历史审计文档迁入 `docs/archive/`，
  当前 README、AGENTS、engine/local/cloud README 与运行手册改为实际路径；
- contracts 拆为 local-app / cloud-internal / external-app 三份：
  Cloud 105 条 `/internal/v1/*` route 与 BFF 18 条 external operation 均由真实
  Route/BffRoutes 校验，`check-contracts.py` 绑入 verify；
- 内部依赖守卫重写为 `scripts/check-deps.py`：动态发现 33 个叶子模块，按精确 FQN
  校验直接依赖、main/test scope 与死依赖；
- artifactId 统一为 `jujin-engine-*` / `jujin-local-*` / `jujin-cloud-*` / `jujin-bff`；
- 删除 `engine-object`，`FileObjectStorage` 迁入 local-storage；`BuildFreshness`
  迁入 local-app；CloudStartup 不再执行 local SQLite 布局守卫；
- 12 个离线导入 CLI 与 importer 实现完整拆入 `cloud-ops`；
  cloud-core/cloud-http/cloud-runner 不再带 SQLite driver；
- Cloud Runner 兼容旧 `agent.cloud.run-worker.enabled`，文档明确当前只注册
  `diagnosis.full`；
- engine 的部署分支改为注入 `HostProfile`，local `LocalHostProfile` 移出 engine；
- local HTTP/API 边界整体归位 local-http（HttpModule/filter/setup/settings/OpenAPI），
  local-app 只保留启动、组合与发行；
- BFF 拆为 http/json/security/model/port/auth/wallet/billing/storage 包；
  抽出 BffProxy，保留 virtual-thread HTTP executor；
- 新增 `jujin-local-adapters`，domain-specific 文件实现迁出 engine；
  assess/content/quant/market/memory/site 的 store/checkpoint 均改由 local primary
  绑定，engine-composition 仅保留 in-memory/空默认；
- `engine-testkit` 被 local/cloud 的 memory/portfolio repository contract 复用；
- `SessionStore` 拆出 `SessionRepository`：engine 保留事件流/三态/queue 领域语义，
  `FileSessionRepository` 迁入 local-adapters；engine 直接 host-path 注入清零；
- engine HTTP 包名对齐：`com.jujin.agent.web.* -> com.jujin.agent.http.*`，
  handlers 收口为 `com.jujin.agent.http.handlers`；
- 28 个 local HTTP route/handler 集成测试从 local-app 迁入 local-http 并启用；
- cloud 新增 `ObjectRecommendationStore`、`PostgresSectorHistory`、
  `ObjectEventBackfillStateStore`，对应端口不再落 in-memory/空默认；
- local-http 与 BFF 新增公开 `GET /meta` HostProfile 发现端点；local 路由 161/152、
  external-app 18 operations，OpenAPI 快照与契约已同步；
- WebUI 新增 `bff-generated.ts`、HostProfile helper 和 `check:bff-api-types`，
  external-app contract 漂移进入 build 检查；
- cloud-core 发布 PostgresTestSupport test-jar，删除 cloud-ops/cloud-runner 重复实现。
- `cloud-ops` 纳入覆盖率棘轮（55% 门槛）；
- engine-http-handlers 增加独立行情/评分 DTO 映射单测；
- cloud-core/store 拆出 object/session/job/scheduler 子包；
- cloud-core/store 再拆 market/account/diagnosis 子包，根目录仅保留 CloudDatabase；
- engine-session 增加 InMemorySessionRepository 领域单测（事件幂等/seq 续接/live 派生/
  消息归档/队列恢复/清理）；local-http/local-adapters/local-storage/engine-session 纳入覆盖率棘轮；
- 修正覆盖率门：engine 模块统一使用 local-app aggregate，避免本地集成测试被漏算。
- engine-http-handlers 按 analysis/market/metrics/content/profile/runtime/ledger 拆包；
- 最终结构收口：main source split package 常驻守卫、重复测试资产清理、
  重构状态文档标记完成；
- engine account/ledger/scheduler 完成 model/port/service 分层，market/quant/cloud 入口包收敛；
  main source exact split package 降至 0。
- BFF external contract 增补 `GET /bff/v1/sessions/{id}/events` SSE；
- WebUI 接入 HostProfile 动态 apiBase、登录页、Bearer/401 refresh、capability 路由过滤
  与 cloud fetch-stream SSE；前端 67 tests / build 通过。
- BFF 抽出 `BffHttpRouter`，`BffApplication` 521 → 257 行；
  产品确认一用户一账户，不做多账户切换；
- engine-assess / engine-http-support 持久化测试改用 @TempDir + StorageLayout，
  消除测试写真实 home 的隔离问题。

---

## 前端响应类型改由 OpenAPI 生成（2026-11-19）

- `ApiContracts` 补齐审批/问题/回退/对话历史之后，继续把前端手写 DTO 对应的
  嵌套形状命名化：`StockScore`、`BatchRecommendations`、`LedgerBucket`、
  `LedgerPendingRow`、`DiagnosisHistoryRow`、`AnalystReport`、`ReportDetail`；
- 建模路由 48 → 54，`x-unmodeled` 106 → 100；新增 `GET /api/batch/recommendations`
  与报告详情 schema；
- 新增 `scripts/gen-api-types.mjs`：从 `docs/openapi.json` 生成 `src/api/generated.ts`
  （66 个 schema）；`gen:api` / `check:api-types` 进 `npm run build`，契约漂移即失败；
- market/diagnosis store、Batch/Reports/SavedReports/Chat/Backtest 视图改用生成类型；
  只有未建模端点（指标序列、搜索、metrics）保留本地视图类型。

---
## 前端 API client 统一（2026-11-19）

- 新增 `src/api/client.ts`：base URL、JSON 头、query 拼接、204/空 body 语义，
  错误 envelope `{error, code, details}` → `ApiError(status, code, message, details)`；
- 15 个文件的 53 处裸 `fetch` 全部收敛（store / 组件 / 视图），页面只处理业务语义；
- 新增 `scripts/check-api-fetch.mjs`（绑 `npm run build`）：除 client 外出现裸 fetch 直接失败；
- 新增 11 个 client 单测（成功/204/错误 envelope/旧 `{error}`/非 JSON/headers/文本）；前端测试 23 → 35。

---
## 文档一致性守卫与文档瘦身（2026-11-19）

- 新增 `scripts/check-docs.py`：README/AGENTS 的模块数、DAG 节点与类型、
  路由注册/唯一路径、分析师数必须与 pom/图文件/HttpModule 一致，绑进 `verify`；
- `docs/refactor-state.md` 5919 → 418 行：只留基线、守卫边界、最近一轮（R67）、剩余与约束；
  历史迁 `docs/archive/refactor-state-history.md`（带索引）；
- `CHANGELOG.md` 8832 → 154 行：保留 R66–R50，更早的 274 轮迁
  `docs/archive/CHANGELOG-2026-11-earlier.md`；
- 清掉源码里 12 处 H2 时代的布局注释（公开库已是 5 个 SQLite），修正 README 的
  “9 模块基线”等过期表述；AGENTS 的 DAG 描述改为可机检的类型分布。

---

## R66 真实语料门禁修复（2026-11-18）

- `check-real-corpus.sh` 适配 AGENTS 当前触发线格式；
- 修复 `$THRESHOLD（` 被 bash 当成变量名导致的 unbound variable；
- 机械扫描 2/12，仍低于 12 条触发线。

---

## R65 CI 流水线与端到端冒烟（2026-11-18）

- `jujin-bff` 新增 verify workflow（PostgreSQL + 全量测试 + artifact）；
- `jujin-agent` 新增 smoke workflow 与 local/cloud/nginx 三个冒烟脚本；
- 真实 LLM 的 Cloud E2E 改为手动 `cloud-e2e.yml`，SSE 作 artifact；
- 新增 `docs/ci.md`。

---

## R64 TUI 剩余命令路由回归（2026-11-18）

- 新增 `TuiCommandDispatchTest` 4 例，覆盖报告/校准/导出/模型/数据/会话/定时任务/
  回测取消等命令的真实分发与端点；
- `/export` 验证真实写文件，`/sessions`、`/sched` 验证补全缓存刷新；
- 测试 Agent 2210 → 2214。

---

## R63 Cloud full 诊断并行化与 Nginx 生产验证（2026-11-18）

- 诊断图把催化剂、关键假设移到辩论后的并行段，风险三立场按轮并行（只读上一轮）；
  图节点 40 → 46，主链路少两段串行 LLM；
- `AgentLoop` 同一轮只读工具并发执行；manager 新增 `ask_analysts` 批量追问，
  一次扣预算、并发问多位分析师，写入/联网工具仍严格串行；
- 生产 Nginx 配置用临时证书 + 本机 BFF 实跑：`nginx -t` 通过，HTTP/2 SSE、
  `x-accel-buffering: no`、`/internal` 404 均验证；
- Cloud full 同账户：基线 546s，首轮并行化 524s；manager 批量追问实跑 77s
  （2 轮/3 工具，原 92–128s）。后续 554s/654s 的慢样本由单节点 LLM 尖峰主导
  （observer 103s、plan 102s、debate 70s），provider 延迟方差仍是主要噪声。

---

## R62 基础设施调度自动选主与任务级锁（2026-11-18）

- 新增副本级 `SchedulerLeasePort`（cloud PostgreSQL 选主，local 单进程内存）；
- 新增任务级 `SchedulerJobPort` 与 `cloud_scheduler_run` 跨副本 run 账本；
- `/api/scheduler` 返回 leader/租约/最近 run；TUI 补全会话与定时任务 id；
- 新增 V18 迁移与 14 个测试。

---

## R61 D14 评分缓存启用与 AnalystBase 组合化（2026-11-18）

- 生产工厂启用磁盘评分缓存；原子写入、按文件时间清理历史 as-of 缓存；
- `AnalystBase` 的执行状态/LLM 预算/模板抽到 `AnalystRuntime` 组合组件；
- 新增缓存测试 2 个，测试 Agent 2190 → 2192。

---

## R60 BFF 旧计费表 drop 与告警 A1–A3（2026-11-18）

- 删除 `bff_billing_reservation` / `bff_model_price`；
- 增加账单超时 AlertPort/Webhook、签名、失败重试与投递状态；
- BFF 测试 16 → 20。

---

## R59 Cloud Agent 完整诊断 E2E 耗时基线（2026-11-18）

- Cloud full 600519 实测 546s / HTTP 200；历史基线 649s，300s 超时不合理；
- 新增 `scripts/check-cloud-diagnosis-e2e.sh`，默认 1200s 并校验最终 result；
- 文档记录 full 的 LLM 调用规模与缓存复跑行为。

---

## R58 P1-1 提示词去重与角色 ID 收口（2026-11-18）

- 抽出 `PromptRules.PM_DECISION_CORE` 与 `ANALYST_JSON`；
- 合并风险辩论与交易方案提示词；
- 删除旧 `role_*` 兼容映射；
- 新增 4 个去重测试，测试 Agent 2186 → 2190。

---

## R57 TUI P2 状态可操作、补全与错误出口（2026-11-18）

- `/status` 增加可执行命令提示；
- 命令/子命令 Tab 补全；
- `postApproval` 错误改走 Terminal；
- 测试 Agent 2184 → 2186。

---

## R56 回测取消与定时任务运行/暂停（2026-11-18）

- 回测服务支持协作式取消，状态 `CANCELLED`，TUI 增加 `/bt cancel`；
- 定时任务支持暂停与手动运行，TUI 增加 `/sched pause|run`；
- 路由 149 → 152；测试 Agent 2181 → 2184。

---

## R55 TUI 长命令安全与翻页（2026-11-18）

- `/backfill` 执行前确认；
- `/diag` 检查 SSE HTTP 状态并修正路径拼接；
- `/audit` 支持 limit/offset 翻页；
- `/sched runs <id>` 查看运行历史；
- 新增 5 个测试，测试 Agent 2176 → 2181。

---

## R54 TUI P1 事件、run/watch 与 HITL 过程流（2026-11-18）

- 补齐诊断、账单、上下文摘要、证据时效和接地告警事件渲染；
- 新增 `/run`、`/run-cancel`、`/watch`；
- HITL 最后决策后订阅恢复轮事件流，显示工具进度与正文；
- 新增 5 个测试，测试 Agent 2171 → 2176。

---

## R53 TUI 队列恢复与续订阅（2026-11-18）

- `/continue [sessionId]` 从 `lastSeq` 之后重新订阅事件流，恢复重启/其他客户端排入的队列；
- 状态接口增加 `lastSeq`；队列跑空自动停止；
- 新增 2 个测试，测试 Agent 2169 → 2171。

---

## R52 TUI 历史与回退确认（2026-11-17）

- 新增 `/history [sessionId]`，显示 turnId 与最近 rewind 点；
- `/rewind` 执行前要求确认，默认取消；
- 新增 2 个测试，测试 Agent 2167 → 2169。

---

## R51 TUI 批量审批与 /approve 简写（2026-11-17）

- `/approvals approve|deny` 支持一次处理全部待定调用；
- 新增 `/approvals approve-all`、`/approve`、`/deny`；
- 已决策调用不再重复提交；新增 2 个测试，测试 Agent 2165 → 2167。

---

## R50 TUI 待处理项直接动作（2026-11-17）

- `/approvals` 支持直接批准/拒绝；
- `/questions` 支持直接回答/撤回，并支持选项编号；
- 新增 2 个命令测试；测试 Agent 2163 → 2165。

---
