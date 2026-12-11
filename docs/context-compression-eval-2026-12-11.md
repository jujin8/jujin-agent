# 上下文压缩真实长会话评测（2026-12-11）

## 结论

把本机现有的 3 条真实长会话导出为 `ContextRecallEvalTest` 语料，并跑了两档：

```text
P0 轮内压缩（确定性）  18/18 通过（合成 15 + 真实 3）
P1 跨轮摘要（Qwen4）   9/9 通过（约 242s）
```

仍未达到 `AGENTS.md` 的 **12 条累计触发线**，所以这是一次小规模真实基线，
不是总体准确率或统计显著性结论。

## 语料

来源：`~/.jujin-agent/accounts/local/sessions/*/events.jsonl`，用
`scripts/export-session-fixture.py` 导出；6 位代码做确定性置换，金额和日期原样。

| id | 消息 | 字符 | 预算 | 人工确认 facts |
|---|---:|---:|---:|---|
| `real-local-main` | 226 | 26910 | 9418 | `2026-10-23`, `603750` |
| `real-local-watch` | 129 | 112526 | 39384 | `605009`, `5.07` |
| `real-local-verify-drawdown-110128` | 39 | 23871 | 8354 | `20.69`, `203.59` |

facts 是结论依赖的事实，不是脚本自动挑的候选：分别对应最终失效信号日期/标的、
九号公司代码/招商银行主力净流出、单季毛利率/K 线源收盘价。

## 运行

P0：

```bash
mvn -o -pl jujin-engine/engine-harness -am \
  -DskipFrontend=true -Dtest=ContextRecallEvalTest -Dsurefire.failIfNoSpecifiedTests=false test
```

P1（真实模型，本次使用本机 Qwen4 OpenAI 兼容服务）：

```bash
export LLM_API_KEY=local-qwen4
export LLM_BASE_URL=http://127.0.0.1:8000/v1
export LLM_FAST_MODEL='unsloth/Qwen4-35B-A3B-GGUF:UD-Q4_K_M'
mvn -o -pl jujin-engine/engine-harness -am \
  -DskipFrontend=true -Dtest=ContextRecallEvalTest#p1DigestKeepsKeyFacts \
  -Djj.eval.digest=true -Dsurefire.failIfNoSpecifiedTests=false test
```

P1 默认关闭，属于手动成本；基线已从 6 抬到 9（`ContextRecallEvalTest.digestBaseline`）。

## 覆盖与限制

- 真实语料只有 3/12 条，尚未到统计基线触发线；
- 会话来自 local 账户的真实使用，已做代码置换；金额/日期/结论仍可能需要进一步人工脱敏；
- P0 是确定性压缩，验证“压缩后关键事实还在”；
- P1 用本机 Qwen4 验证摘要召回，模型/服务变化后应重跑并更新基线；
- 评测不覆盖前端展示、SSE 回放或真实用户主观质量。
