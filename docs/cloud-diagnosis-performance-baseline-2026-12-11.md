# Cloud 诊断性能现状与行为批准前基线（2026-12-11）

> 状态：**已收尾（2026-12-11）**。Cloud full 的既有功能路径已真实跑通，性能优化不在
> 当前里程碑执行；本文保留历史基线、当前配置和后续复测方法，等环境/行为批准后再做。
> 本文不声称今天重新跑过 Cloud full；当前环境缺少可用的 Cloud 市场数据和 LLM 服务。

## 0. 收尾结论

- **功能可用**：Cloud `600519 mode=full` 历史真实 E2E 已 HTTP 200 并收到最终 result；
- **性能待优化**：历史基线 546s，慢样本 649–654s；本轮没有改轮次、模型、并行策略或提示词；
- **不阻塞当前主线**：这是一条已记录的性能优化线，不是功能缺陷；
- **后续触发**：Cloud 市场数据 + LLM 服务可用后，先跑 3 次同条件复测，再按本文的
  目标/质量/费用门禁做行为批准；优化时保留配置回滚能力。

## 1. 结论摘要

- Cloud `600519 mode=full` 的历史基线是 **546s**；历史最慢样本约 **649–654s**。
- 同一轮诊断约 **27 次 LLM 调用**，由 7 个分析师、3 轮多空辩论、2 轮风险辩论、
  Manager/Plan/Trader/PM 等阶段组成。
- 风险三立场已经按轮并行（`risk_fork_*` / `risk_join_*`），不是本轮新的优化点。
- 主要耗时仍由 provider 单节点延迟尖峰主导；R63 的慢样本中 observer 103s、
  plan 102s、debate 70s。
- 优化必须同时满足：时延目标、质量回归、费用上限、可回滚；不能只看总耗时。

## 2. 历史实测数据

来源：`docs/archive/refactor-state-history.md` R59/R63（2026-11-18，真实 Cloud + 真实 LLM）：

| 场景 | 耗时 | 说明 |
|---|---:|---|
| Cloud `600519 full` | 546s | R59 基线，HTTP 200，最终 result |
| 历史慢基线 | 649s | 同量级，provider 延迟方差 |
| R63 首次并行化 | 524s | 图结构调整后的首轮 |
| R63 后续样本 | 554s / 654s | 慢样本由单节点 LLM 尖峰主导 |
| Manager 批量追问 | 77s（2 轮/3 工具） | 原 92–128s 串行轮次 |

R63 的阶段定位：

```text
manager                  92s
多空辩论（bull/bear）    153s
风险辩论                  116s
慢样本：observer 103s、plan 102s、debate 70s
```

这些是历史 Cloud 真实数据，不是今天的重新采样；当前 `docs/scale-testing` 等测试不能替代
诊断延迟基线。

## 3. 当前代码配置（静态事实）

- DAG：46 个节点（31 个 activity）；`graphs/stock-diagnosis.json`
- 分析师：7 个
- 多空辩论：3 轮；风险辩论：2 轮
- 风险三立场：同一轮并行（aggressive/conservative/neutral）
- 典型 full 调用量：约 27 次 LLM 调用（`check-cloud-diagnosis-e2e.sh` 注释）
- 客户端基线超时：`CLOUD_DIAGNOSIS_TIMEOUT_SECONDS=1200`
- 当前本机验证条件：
  - LLM 端点 `http://127.0.0.1:8000/v1` **当前未监听**；
  - PostgreSQL `jujin8` 只有 `cloud_sched` 账户/会话 schema，没有 `cloud_bars`/`cloud_fin_data`
    等 Cloud 市场数据；
  - 因此今天没有可重复、可比较的 Cloud full 样本，不能伪造新数字。

## 4. 下一步复测配方

环境具备后，固定 `600519`、`mode=full`、同模型、同账户，连续跑 3 次：

```bash
export CLOUD_DIAGNOSIS_CODE=600519
export CLOUD_DIAGNOSIS_MODE=full
export CLOUD_DIAGNOSIS_TIMEOUT_SECONDS=1200
export CLOUD_DIAGNOSIS_OUTPUT=/tmp/cloud-full-$(date +%s).sse
bash scripts/check-cloud-diagnosis-e2e.sh
```

每次记录：

- 端到端耗时、HTTP 状态、最终 result；
- `node_attribution` 的节点耗时（重点 manager / debate / risk / plan / observer / pm）；
- LLM 调用数、失败/重试、usage（若 provider 返回）；
- provider 单请求 P50/P95，不要只看平均；
- 质量回归集（至少 `600519`、`300750`）的结论、关键事实和置信度。

## 5. 行为批准前需要确认

### 目标

- [ ] 目标 P50 / P95 端到端时延（例如 9 分钟内 P50、11 分钟内 P95）
- [ ] 最长可接受时间（当前 1200s 客户端超时）
- [ ] 允许的 LLM 调用数/费用上限
- [ ] 质量基线：决策、仓位、关键事实、置信度不得退化

### 候选优化（按行为影响排序）

1. **不改变行为的性能项**
   - provider 请求重试/超时策略
   - 节点耗时埋点与慢节点告警
   - 相同输入的 cached-state/历史复用
   - 批量追问与只读工具并发（已有部分）
2. **改变轮次/并行度**
   - 多空辩论 3 轮 → 2 轮：预计减少一段 LLM 时间，但改变论证深度
   - 风险辩论 2 轮 → 1 轮：减少一次三立场并行批次，但降低风险交叉质询
   - 风险三立场已并行，不再重复做“并行风险席”
3. **改变模型/提示词**
   - fast/deep 模型分工、prompt 长度、输出 token 上限
   - 必须做质量 A/B，不能只以时延决定

### 发布门禁

- [ ] 3 次复测 P95 达标
- [ ] 质量回归集无退化
- [ ] 单节点慢请求可通过 provider 指标定位
- [ ] 可通过配置回滚轮次/并行策略
- [ ] 不改变账单口径和计价

## 6. 当前结论

现状数据支持“瓶颈主要在 LLM 串行阶段和 provider 尖峰，而不是 Cloud 数据读取”这一判断，
但还不足以批准具体行为改动。先完成 3 次真实 Cloud 复测，再决定是否减少辩论轮次或调整
模型/并行策略。
