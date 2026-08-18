# 本地存储命名规范

> jujin-agent v0.0.17 | 根目录: `~/.jujin-agent/`

---

## 目录结构 (v0.0.12+ — 按内容生命周期分层)

```
~/.jujin-agent/
├── bin/                        # 可执行文件
│   ├── jujin-agent.jar         # 部署 jar
│   └── jujin-agent.sh          # 启停脚本
├── config.json                 # 唯一机器配置 (LLM key/DB/调度参数)
│
├── market/                     # 市场数据 — 采集自外部API，可重建
│   ├── kline/{M}/{C}.bin       # K线 — 56 bytes/record (日/周/月)
│   ├── news/{C}.jsonl          # 新闻缓存
│   ├── fundflow/{C}.jsonl      # 资金流缓存
│   ├── announcements/{C}.jsonl # 公告缓存
│   ├── consensus/{C}.jsonl     # 一致预期
│   ├── sectors/{S}_{T}.jsonl   # 板块快照
│   ├── stock_info.jsonl        # 全量股票信息索引
│   └── stocks.jsonl            # 股票名索引
│
├── store/                      # 持久业务数据 — 应用写入，不可丢
│   ├── diagnosis/
│   │   ├── history/{M}_{C}.jsonl      # 诊断历史 (append-only)
│   │   ├── memory/{C}_{S}.json        # 诊断记忆
│   │   └── index/{M}_{S}.jsonl        # 风格索引
│   ├── watchlist/{M}.json             # 自选列表
│   ├── profiles/{uid}.json            # 投资画像
│   ├── portfolio.json                 # 虚拟持仓
│   ├── alerts.json                    # 价格预警
│   ├── fundamentals.mv.db             # H2 业务库 (L1 基本面 fin_data + L2 因子/技术指标，2026-08 合并)
│   ├── market.mv.db                   # H2 回测快照库 (每日市场快照 daily_chunk，回测热数据)
│   └── fundamentals.lock.db           # H2 锁文件
│
├── runtime/                    # 瞬态 — 进程生命周期 / 24h TTL
│   ├── agent.pid               # 守护进程 PID
│   ├── checkpoint/{C}_{M}.json # 诊断断点
│   └── backfill/progress.json  # 回填进度
│
├── outputs/                    # 产出 — 可重建的计算结果
│   ├── backtest/{S}_{start}_{end}_{ts}.json  # 回测结果
│   ├── backtest/latest_result.json           # 最新回测快照
│   ├── batch/{date}/scores.jsonl             # 批量评分
│   └── recommendations/
│       ├── today.json          # 今日推荐
│       └── daily.jsonl         # 推荐历史
│
└── logs/                        # 日志
    ├── agent.log               # 全量 (100MB x 30 轮转)
    ├── scheduler.log           # 调度器
    └── backtest-{S}-{ts}.log   # 回测交易日志 (每趟独立)
```

## 分层说明

| 层 | 生命周期 | 可丢？ | 说明 |
|---|---|---|---|
| `config.json` | 部署时设定 | 否 | LLM key、DB 连接、调度参数 |
| `bin/` | 部署时放入 | 否 | jar + 启停脚本 |
| `market/` | 按需采集，随时重建 | 可 | K线、新闻、资金流等外部数据 |
| `store/` | 随使用演化，永久保留 | 不可 | 自选、画像、诊断历史、记忆、H2 数据库 |
| `runtime/` | 24h TTL | 可 | 检查点、回填进度 |
| `outputs/` | 按需重新计算 | 可 | 回测结果、批量评分、推荐 |
| `logs/` | 30天轮转 | 可 | 应用日志、调度日志、回测日志 |

## 命名规则

### K线文件
```
market/kline/{M}/{code}{period}.bin
  M = CN | US | HK
  period = (空) | _W | _M
```

### JSONL 缓存文件
```
market/{type}/{code}.jsonl
  type = news | fundflow | announcements | consensus
```

### 诊断文件
```
store/diagnosis/history/{M}_{code}.jsonl     # 按 market_code 分区
store/diagnosis/index/{M}_{style}.jsonl      # 跨股查询索引
store/diagnosis/memory/{code}_{style}.json   # 反思记忆
store/diagnosis/analyst-cache/{code}_{style} # 分析师中间结果缓存
store/diagnosis/node-cache/{node}.json       # DAG 节点级缓存
store/calibration/kelly.json                 # Kelly 校准参数
```

### 板块快照
```
market/sectors/{source}_{type}.jsonl
  source = eastmoney | derived | fuyao
  type = industry | concept
```

### 回测结果
```
outputs/backtest/{strategy}_{start}_{end}_{timestamp}.json
```

## 文件加载机制

| 路径 | 加载时机 | 写入者 | 读取者 |
|---|---|---|---|
| `config.json` | 启动时 | 用户 | AgentConfigLoader |
| `market/kline/*.bin` | 采集/查询时 | DataCollector | KlineStore, FactorEngine |
| `market/news/*.jsonl` | 采集时 | NewsCache | FactorEngine (sentiment) |
| `market/sectors/*.jsonl` | 采集时 | SectorCollector | SectorHeatService |
| `store/watchlist/*.json` | 查询时 | WatchlistStore | DataCollector |
| `store/diagnosis/history/*.jsonl` | 诊断后 | DiagnosisStoreV2 | AnalysisHandlers |
| `store/diagnosis/memory/*.json` | 反思后 | DiagnosisMemory | AnalyseGraph |
| `store/diagnosis/index/*.jsonl` | 诊断后 | DiagnosisStoreV2 | History handlers |
| `runtime/checkpoint/*.json` | 诊断中途 | DiagnosisCheckpoint | AnalyseGraph (resume) |
| `runtime/backfill/progress.json` | 回填时 | BackfillService | DataReadinessChecker |
| `outputs/backtest/*.json` | 回测后 | BacktestSerializer | AnalysisBatchHandlers |
| `outputs/batch/{date}/scores.jsonl` | 批量评分后 | BatchDiagnosisService | RecommendationService |
| `outputs/recommendations/*.json` | 评分后 | RecommendationService | API / CLI |
| `logs/*.log` | 持续 | SLF4J→JUL | 运维 |
