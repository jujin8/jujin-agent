# Phase 0 工程盘点基线

> 快照时间：2026-12-03。此文件是重拆分前的基线，模块/类数量后续会变化。  
> Phase 1 更新：`engine-model` / `engine-ports` / `engine-testkit` 已建立；全部纯 storage/model 与 storage/port 已迁入 engine；scheduler、secret/setting、纯 Evidence model、AgentConfigLoader/StoragePaths 也已上移；runtime/session/effects/indicators 主实现与 account domain、ledger、content、judgment、quant、harness 进入 engine；cloud 直接依赖改为 engine-account/engine-ledger/engine-session/engine-runtime/engine-effects；旧 storage/runtime/session/effects/indicators 只剩 adapter/兼容层。

## 1. 当前 Maven 模块

```text
runtime
effects
storage
session
indicators
content
account
ledger
market
quant
judgment
assess
abilities
harness
server
app
cloud
cli
```

当前共 18 个模块，全部由根 `jujin-agent` parent 串联。

## 2. 已知目标冲突

### 2.1 cloud 依赖 server

当前构建依赖：

```text
jujin-agent-cloud
  -> jujin-agent-server
```

`server` 同时包含本地 HTTP/Wiring/scheduler 等职责。目标：

```text
cloud -> engine
cloud !-> server/local
```

这是 Phase 1 之后最先要消除的跨项目耦合。

### 2.2 storage 混合 ports 和 SQLite 实现

当前 `jujin-agent-storage` 同时包含：

```text
port/      → 接口，应进 engine-ports
model/     → 纯模型，应进 engine-model
db/        → SQLite 实现，应进 local-sqlite
object/    → ObjectStoragePort + FileObjectStorage
memory/    → 端口 + 文件/账户实现
evidence/  → 端口 + 存储实现
```

目标：

```text
engine-ports
engine-model
local-sqlite
cloud-pg
cloud-object
```

### 2.3 server 混合 composition/local web

当前 `jujin-agent-server` 包含：

```text
analysis/  → wiring/composition
web/       → local HTTP
scheduler/ → 调度任务
watch/     → 本地盯盘
command/   → 命令
```

目标：

```text
local-web
local-wiring
engine-abilities（use case）
cloud/runner（cloud scheduler adapter）
```

### 2.4 app/server/cli 仍需重新归属

当前：

```text
app   → local composition
cli   → TUI 入口
server→ local HTTP + shared wiring
```

目标：

```text
local-app
local-tui
local-web
local-wiring
```

### 2.5 资源没有按工程归属冻结

当前资源分布：

```text
runtime/src/main/resources/prompts
harness/src/main/resources/prompts
assess/src/main/resources/prompts
assess/src/main/resources/graphs
storage/src/main/resources/db/schema/*
cloud/src/main/resources/db/schema/*
app/src/main/resources
```

目标：

- prompts/graphs → engine；
- local SQLite schema → local-sqlite；
- cloud PG schema → cloud-migrations；
- local webui → local-web/webui；
- cloud/BFF config 模板 → cloud/bff。

## 3. 当前生产入口清单

必须在拆分后保留到正确宿主：

```text
local:
  AgentApp.main
  TuiMain.main

cloud:
  CloudApp.main
  CloudRunnerApp.main
  QuoteSqliteImportApp.main
  ReferenceSqliteImportApp.main
  ReferenceFinDataImportApp.main
  FactorSqliteImportApp.main
  FactorArchiveImportApp.main
  CloudBarPartitionMigratorApp.main
  CloudDataRetentionApp.main
  CloudStorageStatsApp.main

ops / migration:
  FactorCompactTool.main
  FactorArchiveTool.main
  FourDbMigrate.main
  PurgeDelisted.main
  DataL0Check.main
  ObjectStorage*App.main
```

Engine 最终不得包含任何 production `main()`。

## 4. 当前测试基线

测试类的模块分布（粗粒度）：

```text
abilities 42
account 3
app 82
assess 77
cli 22
cloud 51
content 23
effects 4
harness 40
indicators 2
judgment 6
ledger 3
market 46
quant 41
runtime 34
session 9
storage 47
```

Phase 0 的目标不是按这些数字移动测试，而是先记录基线；拆 module 时逐块迁移对应测试。

## 5. 第一阶段必须产出的表

### 5.1 Ports 清单

从 `storage/port`、`storage/object`、`storage/memory`、`storage/evidence` 中提取：

```text
KlineReadPort / KlineWritePort
FundamentalPort / FundamentalStorePort
ObjectStoragePort
JobStore / RunStore
AgentMemoryPort
EvidenceGateway / EvidenceStore
Market data ports
...
```

### 5.2 Composition 清单

从 `server/wiring`、`cloud/wiring`、`app` 中提取：

```text
local EngineBuilder 参数
cloud EngineBuilder 参数
local/cloud executor/clock/config
lifecycle start/close
```

### 5.3 Contract 清单

先冻结两个契约：

```text
BFF -> Cloud internal chat/stream
BFF -> Cloud billing turn lookup
```

## 6. 第一阶段禁止事项

```text
不把 engine 做成可启动 app
不让 cloud 依赖 local/server
不把 SQLite/PG 实现放进 engine-api
不把 BFF DTO 放进 engine
不一次性重命名所有 package
不在 Phase 1 前删除旧模块
```
