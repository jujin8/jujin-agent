# fa CLI 使用说明

> jujin-agent v0.0.19 | 启动器: 仓库 `bin/fa.sh`（Linux/macOS）/ `bin/fa.bat`（Windows）；部署时可放 `~/.jujin-agent/bin/`

`fa` 是 jujin-agent 的命令行工具，通过 HTTP 连接后端 API。自动检测 agent 端口，也可通过 `FA_API_URL` 环境变量覆盖。

```bash
fa.sh <命令> [选项...]

# 示例
fa quote 600519
fa kline 600519 --bars 60
fa search 茅台 --limit 5
fa backtest 600519 --from 2025-01-01
```

---

## 行情数据

### `quote` (别名 `q`) — 实时行情

```bash
fa quote 600519              # A 股
fa quote AAPL                # 美股（自动识别）
fa quote 00700               # 港股（自动识别）
```

### `kline` (别名 `k`) — K 线数据

```bash
fa kline 600519              # 默认最近 30 条
fa kline 600519 --bars 120   # 指定条数
```

### `indicator` (别名 `i`) — 技术指标

```bash
fa indicator 600519 --name macd
fa indicator 600519 --name rsi
fa indicator 600519 --name kdj
fa indicator 600519 --name boll
fa indicator 600519 --name ma
```

### `search` (别名 `s`) — 搜索股票

```bash
fa search 茅台
fa search 银行 --limit 20
```

### `screen` — A 股选股信号

```bash
fa screen                    # MA 金叉信号
```

### `overview` — 自选概览

```bash
fa overview CN               # A 股自选概览
fa overview US               # 美股自选概览
fa overview HK               # 港股自选概览
```

---

## 诊股

### `diag` (别名 `d`) — 股票诊断

```bash
fa diag 600519               # 默认 full 模式
fa diag 600519 --mode light  # 轻量模式
fa diag 600519 --mode medium # 中等模式
```

### `report` — 诊断报告（完整版）

```bash
fa report 600519
```

### `rerun` — 重新诊股

```bash
fa rerun 600519
```

### `trend` — 诊断趋势

```bash
fa trend 600519
```

### `latest` — 最新诊断结果

```bash
fa latest
```

### `history` (别名 `hist`) — 诊股历史

```bash
fa history 600519
fa history range --from 2026-01-01 --to 2026-07-01
```

### `recent` — 最近诊断记录

```bash
fa recent
```

### `compare` — 多股对比

```bash
fa compare 600519 000858 601318
```

---

## 策略 & 评分

### `score` — 单股多策略评分

```bash
fa score 600519                      # 默认策略评分 + 因子明细
fa score 600519 --strategy aigu      # 指定策略 (aigu/value/momentum/garp)
```

### `batch` — 批量评分

```bash
fa batch                     # 触发评分
fa batch --scores            # 查看今日评分
fa batch --scores --strategy momentum  # 按策略筛选
fa batch --recommend         # 查看三策略推荐
```

### `backtest` (别名 `b`) — 回测

```bash
# 单股回测
fa backtest 600519 --from 2025-01-01

# 策略回测
fa b --strategy momentum --topN 10 --from 2025-06-01

# 批量回测
fa backtest CN --batch
fa backtest CN --batch --csv

# 查看结果
fa backtest --latest
fa backtest --list
fa backtest --result <runId> --positions
```

---

## 预计算（加速回测）

### `pc-factor` (别名 `pcf`) — 策略因子

```bash
fa pcf                       # 全量预计算
fa pcf --from 2024-01-01 --to 2024-12-31
fa pcf --no-wait             # 提交后立即返回
```

### `pc-tech` (别名 `pct`) — 技术指标

```bash
fa pct
fa pct --from 2025-01-01
```

### `pc-ready` (别名 `pcrd`) — 预计算就绪检查

```bash
fa pcrd                       # 检查数据是否就绪，未就绪则提示缺哪些源
fa pcrd --from 2025-01-01     # 指定范围
```

### `pc-status` (别名 `pcs`) — 覆盖状态

```bash
fa pcs
```

### `pc-reset` (别名 `pcr`) — 清空

```bash
fa pcr --factor              # 清空策略因子
fa pcr --tech                # 清空技术指标
```

---

## 自选 & 持仓

### `watchlist` (别名 `w`) — 自选管理

```bash
fa w CN                      # 查看 A 股自选
fa w CN --add 600519,000858  # 添加
fa w CN --remove 000858      # 删除
```

### `portfolio` (别名 `pf`) — 虚拟持仓

```bash
fa pf                        # 查看持仓
fa pf execute --code 600519 --decision BUY --conf 80 --pos 10
```

---

## 调度 & 数据采集

### `scheduler` — 调度器

```bash
fa scheduler                 # 查看状态
fa scheduler --run collect   # 手动触发采集
fa scheduler --run batch     # 手动触评分
```

### `collect` — 数据采集

```bash
fa collect --code 600519     # 单只采集
fa collect --stats           # 采集统计
fa collect --freshness       # 数据新鲜度
fa collect --backfill        # 全量预拉取
fa collect --backfill-status # 回填进度
```

---

## 板块 & 情绪

### `sector` — 板块数据

```bash
fa sector trend              # 板块趋势
fa sector acc                # 板块加速度（动量排序）
```

### `sentiment` — 情绪

```bash
fa sentiment CN              # A 股情绪
fa sentiment US              # 美股情绪
```

### `pulse` — 市场脉动

```bash
fa pulse 600519
```

---

## 记忆 & 反思

### `memory` (别名 `mem`)

```bash
fa memory list               # 全部条目
fa memory show 600519        # 单只详情
fa memory reflect 600519     # 触发反思
fa memory delete 600519      # 删除
```

---

## 预警

### `alerts`

```bash
fa alerts                    # 查看
fa alerts --add 600519 --price 1500 --dir above
fa alerts --remove 600519
```

---

## 系统

### `status` — 服务状态

```bash
fa status
```

### `metrics` — 系统指标

```bash
fa metrics
```

### `stats` — 分析引擎统计

```bash
fa stats
```

### `health-all` — 综合健康

```bash
fa health-all
```

### `dag` — DAG 拓扑

```bash
fa dag
```

### `datafeed` (别名 `df`) — 数据源状态

```bash
fa df                        # 概览
fa df --detail               # 逐适配器详情
```

### `profile` — 用户画像

```bash
fa profile get
fa profile guidance-start
fa profile guidance-answer --answer "追求稳健增长"
fa profile guidance-confirm
```

### `data` — 数据统计

```bash
fa data stats
```

## 环境变量

| 变量 | 默认值 | 说明 |
|---|---|---|
| `FA_API_URL` | `http://localhost:8080/api` | 后端 API 地址 |
| `JAR` | `~/.jujin-agent/bin/fa.jar` | CLI jar 路径 |

`fa.sh` 会从 `~/.jujin-agent/runtime/agent.port` 自动读取当前 agent 端口，无需手动配置。
