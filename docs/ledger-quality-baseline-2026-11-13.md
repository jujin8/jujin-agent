# 决策账本质量基线（2026-11-13）

> 目的：在**不新增任何 LLM 调用**的前提下，用当前本地账本回答三个问题：
> 现在的样本是什么、能不能算准确率、最该修的质量问题是什么。
>
> 数据源：`~/.jujin-agent/accounts/local/account.db`（本地 `local` 账户），
> 只读 SQLite 查询；`_replay` 账户账本为空。**没有修改任何数据，也没有调用模型。**

> **后续修复（同日）**：本报告的 P0 质量语义已实现：`decision_ledger` 增加
> `quality/coverage/quality_reason`；失败、降级、未知质量的诊断不进入胜率/校准；
> `confidence=0` 表示未知置信度，仍参与方向胜率/收益，但不进入平均置信度与校准；
> 新增 `GET /api/ledger/pending`。本报告的数据快照仍保留为**修复前基线**，
> 现有 35 行迁移后 quality 会是 `UNKNOWN`，不会当作正常判断。

---

## 0. 结论先行

1. **现在还不能计算准确率**：35 条决策全部未回填（`backfilled_at IS NULL`），
   没有 `ret_at_horizon` / `excess_at_horizon`，不能把“0 条”解释成“0% 胜率”。
2. **当前账本里混入了失败诊断**：2 条诊断的 7 位分析师全部 `retry exhausted`，
   `quality_gate` 仍为成功，PM 仍产出 `HOLD / confidence=0`，并被写进决策账本。
   这会污染后续胜率和置信度校准。
3. **最大的单点质量问题是 `role_policy`**：35 次执行里 15 次失败（42.9%），
   其中 12 次 `retry exhausted`、2 次供应商内容策略拒答、1 次无法解析。
4. **当前样本高度偏斜**：34 条 `HOLD`、1 条 `BUY`、0 条 `SELL`；全部是 `value` 风格。
   这不是可代表策略能力的样本。
5. **下一步应先加“质量/覆盖度”标记，并把失败诊断从账本统计中排除**；
   在最早到期日（`value` 120 交易日，约 2027-05）之前，不应宣称准确率结论。

---

## 1. 快照

| 项 | 值 |
|---|---|
| 账户 | `local` |
| 决策账本行数 | 35 |
| 已回填 | **0 / 35** |
| 有收益/超额 | 0 / 0 |
| 日期范围 | 2026-11-09 ~ 2026-11-11 |
| 决策分布 | HOLD 34 / BUY 1 / SELL 0 |
| 风格分布 | value 35 / 其他 0 |
| 置信度范围 | 0.0 ~ 67.0，均值 47.46 |
| `horizon_days` | 35 条均为 NULL（回填时写入） |
| `role_verdict` | 238 行，0 行已回填 |
| `node_attribution` | 554 行，31 行失败（5.6%） |

### 决策分布

| 决策 | 数量 | 置信度区间 |
|---|---:|---|
| HOLD | 34 | 0.0–67.0（均值 47.18） |
| BUY | 1 | 57.0 |
| SELL | 0 | — |

### 节点失败分布

| 节点 | 执行数 | 失败数 | 失败率 |
|---|---:|---:|---:|
| role_policy | 35 | 15 | **42.9%** |
| role_hot_money | 35 | 3 | 8.6% |
| role_news | 35 | 3 | 8.6% |
| manager | 32 | 2 | 6.3% |
| role_fundamentals | 35 | 2 | 5.7% |
| role_sentiment | 35 | 2 | 5.7% |
| role_lockup | 35 | 2 | 5.7% |
| role_market | 35 | 2 | 5.7% |

失败原因：

- `retry exhausted`：大多数
- `模型拒答（供应商内容策略）`：role_policy 2 次
- manager：1 次非 JSON、1 次达到轮数上限 4
- role_policy：1 次 unparseable LLM output

### 耗时信号

| 节点 | 平均耗时 | 最大耗时 |
|---|---:|---:|
| bear_2 | 68.7s | 107.1s |
| observer | 66.8s | 95.3s |
| neutral_debate | 48.8s | 69.6s |
| role_policy | 26.3s | **302.9s** |
| manager | 21.0s | 191.5s |

这与历史记录里的 `full` 诊断约 649 秒一致：慢主要不在取数，而在辩论/经理/政策节点。

---

## 2. 基线判断

### 2.1 准确率基线：当前不可计算

`decision_ledger` 的 35 行全部：

```sql
SELECT COUNT(*) AS total,
       SUM(backfilled_at IS NOT NULL) AS backfilled,
       SUM(ret_at_horizon IS NOT NULL) AS with_ret
FROM decision_ledger;
-- 35 | 0 | 0
```

这不是“预测全错”，而是**还没有到期结果**。当前 `value` 风格观察期 120 个交易日，
按回填代码的粗估（120 × 1.45 自然日）：

- 2026-11-09 决策：最早约 **2027-05-02**
- 2026-11-11 决策：最早约 **2027-05-04**

在那之前，方向胜率、超额胜率、置信度校准都只能报 `insufficient`，不能报百分比结论。

### 2.2 失败诊断污染账本（P0）

两条诊断的节点明细：

- `000858`：7 位分析师全部 `retry exhausted`，但 `quality_gate.ok=1`，
  账本仍写入 `HOLD / confidence=0`
- `600036`：同样 7 位分析师全部 `retry exhausted`，账本仍写入 `HOLD / confidence=0`

对应 `role_verdict` 里 7 个角色都是 `NEUTRAL`、摘要长度 8–14 字符；
这是“没拿到分析”后的占位，不是真正的判断。

后果：

- 失败样本被算成 HOLD，会稀释方向统计；
- `confidence=0` 被下游当成一个数值参与校准；
- 账本没有 `quality` / `coverage` 字段，事后无法区分“真实 HOLD”和“分析失败”。

### 2.3 样本偏斜（P1）

当前 34 条 `HOLD`、1 条 `BUY`、0 条 `SELL`，全部 `value` 风格。
这只能说明“这批任务大多没有触发交易”，**不能说明策略偏向保守或准确**。
在补齐 momentum / garp / quant 和 SELL 样本前，不应做跨风格结论。

### 2.4 角色判责还没有结果（P1）

`role_verdict` 238 行全部未回填。角色级的“技术面准不准 / 政策面准不准”
目前没有样本，只有观点分布：

- 大多数角色是 `NEUTRAL`
- `role_fundamentals`：33 NEUTRAL / 1 BULLISH
- `role_market`：31 NEUTRAL / 3 BULLISH
- `role_policy`：31 NEUTRAL / 3 BULLISH

这同样不能计算命中率；只能作为“当前输出形状”的快照。

---

## 3. 问题清单（按优先级）

### P0

- [ ] **失败诊断不得作为正常 HOLD 进入账本**
  - 触发：分析师覆盖不足、`quality_gate` 失败、PM/plan/trader 失败
  - 期望：账本增加质量/覆盖度状态，或只在完整诊断后记账；失败样本不能进胜率/校准
- [ ] **`confidence=0` 不能当有效置信度**
  - 当前 3 条 HOLD 为 0；其中 2 条已知是分析师全失败
  - 期望：`NULL` / `UNKNOWN`，而不是 0
- [ ] **等待到期结果，不提前报准确率**
  - 最早到期约 2027-05；在到期前输出必须标注 `insufficient`
- [ ] **修复 `role_policy` 的高失败率**
  - 15/35 失败，12 次 retry exhausted，2 次内容策略拒答
  - 已补：拒答时切到 `LLM_BACKUP_URL`；缓存失败态不再复用；仍失败会进入
    `error_role_policy`/缺失维度
  - 2026-11-13 本地 stub 双网关验证通过（主网关拒答 → 备份返回正常）
  - 未解决：12 次 retry exhausted；当前真实 `LLM_BACKUP_URL` 为空，需配置备份
    网关/供应商后再复测；不要只加盲重试

### P1

- [ ] **补代表性的决策样本**
  - 当前只有 value / HOLD；需要至少覆盖 momentum、garp、quant 和 SELL
- [ ] **质量门控与账本口径对齐**
  - `quality_gate.ok=1` 与 7 位分析师全失败并存，说明它没有覆盖“分析师覆盖度”
- [ ] **补 pending 到期视图**
  - 当前 `horizon_days` 为空是设计使然，但账本页应展示“何时到期 / 还差多久”
- [ ] **降低 full 路径尾部延迟**
  - 重点看 bear_2 / observer / neutral_debate / role_policy，而不是盲目并行所有节点

### P2

- [ ] **统一角色判责的回填展示**
  - 238 条角色观点没有一条有结果，无法回答“哪个角色值得信”
- [ ] **将 `node_attribution` 的失败率纳入质量报告**
  - 目前账本页只展示决策，不展示“这次分析本身是否可靠”
- [ ] **保留当前快照作为未来对照**
  - 本文件就是基线；后续改 prompt/模型/数据后，用同一组查询对比

---

## 4. 建议的下一步

按价值排序：

1. **先改账本质量语义**（P0）：失败诊断不进统计，`confidence=0` 不参与校准；
   这是后续任何准确率结论的前提。
2. **加 pending 到期视图**（P1）：按 `as_of + horizon` 展示待回填数量和最近到期日。
3. **再做一次同口径审计**：不改模型、不换数据，确认失败样本已被排除。
4. **等待最早到期样本**，到期后再计算方向/超额/校准；不要用当前 0/35 编造基线。

---

## 5. 复现查询

只读 SQL（不修改）：

```sql
-- 账本总量/回填
SELECT COUNT(*) total, SUM(backfilled_at IS NOT NULL) filled,
       SUM(ret_at_horizon IS NOT NULL) with_ret
FROM decision_ledger;

-- 决策分布
SELECT decision, COUNT(*) n, MIN(confidence), MAX(confidence), AVG(confidence)
FROM decision_ledger GROUP BY decision;

-- 节点失败
SELECT node, COUNT(*) n, SUM(ok=0) failed,
       ROUND(AVG(elapsed_ms),1) avg_ms, MAX(elapsed_ms) max_ms
FROM node_attribution GROUP BY node ORDER BY failed DESC, avg_ms DESC;

-- 角色观点（尚未回填）
SELECT role, stance, COUNT(*) n FROM role_verdict GROUP BY role, stance;
```

复现环境：

```bash
sqlite3 -readonly ~/.jujin-agent/accounts/local/account.db
```

---

## 6. 审计边界

- 本报告没有新增 LLM 调用；
- 没有删除、修复或重写任何账本行；
- 当前 0/35 是“未到期”，不是失败；
- 历史文档里的 34–37% 方向胜率来自更早/更大的回测样本，**不能直接套到当前账本**；
- 在质量标记和到期样本补齐前，任何“准确率/校准有效”的说法都不成立。
