package com.jujin.agent.abilities.diagnosis;

import com.jujin.agent.assess.assembly.AnalyseGraph;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import com.jujin.agent.ledger.AttributionStore;
import com.jujin.agent.ledger.AttributionStorePort;

/**
 * 诊断 harness 的**工具化** —— 把 39 节点 DAG 交到 agent 手里。
 *
 * <p><b>这是 Phase 2 最重的一块</b>：在此之前 agent 只能查行情/搜新闻，回答不了
 * "这票值不值得买"。`deep_diagnosis` 才让它有真正的分析能力。
 *
 * <p><b>为什么必须区分 light / full</b>（成本差 2 倍以上，agent 必须知道自己花的是什么钱）：
 * <table>
 *   <tr><th>档</th><th>节点</th><th>LLM 调用</th><th>耗时</th><th>什么时候用</th></tr>
 *   <tr><td>light</td><td>21</td><td>12</td><td>数十秒</td><td>先扫一遍、持仓体检、日常跟踪</td></tr>
 *   <tr><td>full</td><td>39</td><td>27（含辩论）</td><td>2–5 分钟</td><td>用户明确要"深挖"、重点票</td></tr>
 * </table>
 *
 * <p><b>三条边界</b>：
 * <ol>
 *   <li><b>默认 light</b> —— 不给 depth 就走便宜的。让"贵"成为一次显式选择。</li>
 *   <li><b>一次最多 5 只</b>（与 HTTP 层的 {@code AnalysisLimits} 同一口径）——
 *       工具层不复用那个常量（它在 web 包），但口径必须一致，否则两处会给出不同答案。</li>
 *   <li><b>不假装有结论</b> —— full 只提交 run，不在本轮等结果；light 同步执行，
 *       但失败/降级/覆盖不足都如实报 status，绝不用空结论冒充"没有风险"。</li>
 * </ol>
 */
public final class DiagnosisAbility implements com.jujin.agent.runtime.tool.Ability {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisAbility.class);

    /** 单次工具调用允许的诊断只数（与 web 层 {@code AnalysisLimits.MAX_DIAGNOSIS_CODES} 同口径）。 */
    public static final int MAX_CODES_PER_CALL = 5;

    /** 只依赖端口 —— 具体图挡在接口后面，工具契约才能离线验证。 */
    private final com.jujin.agent.assess.engine.DiagnosisPort graph;

    /** 归因账本（可为 null：测试/未装配时工具降级说明）。 */
    private final com.jujin.agent.ledger.AttributionStorePort attribution;

    /**
     * 深挖的 run 服务。**为 null 时 full 直接不可用**（明确拒绝，不退回同步）。
     *
     * <p>为什么不留同步退化：那会把"占用整轮数分钟"重新变成一条可选路径，
     * 而这次改动的全部价值就是消掉它。缺口宁可显式报出来。
     */
    private final DiagnosisRunService runs;

    /** run 的查询口（{@code run_status} 工具用）。 */
    private final com.jujin.agent.runtime.run.RunStore runStore;

    @Inject
    public DiagnosisAbility(com.jujin.agent.assess.engine.DiagnosisPort port,
                            com.jujin.agent.ledger.AttributionStorePort attribution,
                            DiagnosisRunService runs,
                            com.jujin.agent.runtime.run.RunStore runStore) {
        this.graph = port;
        this.attribution = attribution;
        this.runs = runs;
        this.runStore = runStore;
    }

    /** 无 run 服务（测试/离线）：full 退回同步，并在输出里明说。 */
    public DiagnosisAbility(com.jujin.agent.assess.engine.DiagnosisPort port,
                            com.jujin.agent.ledger.AttributionStorePort attribution) {
        this(port, attribution, null, null);
    }

    public DiagnosisAbility(com.jujin.agent.assess.engine.DiagnosisPort port) {
        this(port, null, null, null);
    }

    // ── Ability（能力层）────────────────────────────────────
    @Override public String id() { return "diagnosis"; }
    @Override public String name() { return "深度诊断"; }
    @Override public String description() { return "多视角诊断（7 分析师 + 博弈 + 裁决）"; }
    @Override public String whenToUse() { return "要回答「这票值不值得买」时"; }

    @Override public java.util.List<Tool> toolsFor(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        var base = new java.util.ArrayList<Tool>();
        base.add(deepDiagnosis(accountOf(ctx), marketOf(ctx), ctx.events()));
        base.add(diagnosisTiming(ctx));
        String accountId = ctx.accountId();
        if (runStore != null) base.add(runStatus(accountId));
        if (runStore != null && runs != null) base.add(runResult(accountId));
        if (runs != null) base.add(runCancel(accountId));
        return java.util.List.copyOf(base);
    }

    /** 从能力上下文还原账户对象（runtime 只给 id/名，业务对象留在本层构造）。 */
    private static AccountContext accountOf(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        return new AccountContext(ctx.accountId(), ctx.accountName(), null,
            com.jujin.agent.storage.Market.valueOf(ctx.market()));
    }

    private static com.jujin.agent.storage.Market marketOf(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        return com.jujin.agent.storage.Market.valueOf(ctx.market());
    }

public void registerInto(ToolRegistry reg, AccountContext account, Market market) {
        reg.register(deepDiagnosis(account, market));
    }

    Tool deepDiagnosis(AccountContext account, Market market) {
        return deepDiagnosis(account, market, com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP);
    }

    /**
     * 带进度出口的版本 —— **这是 agent 模式的诊断进度来源**。
     *
     * <p>旧路的进度靠前端订阅一条独立 SSE（`/api/analysis/{code}/stream`），
     * 于是"进度"只有网页端能看到，TUI 看不到。现在把 {@code DiagnosisEvent} 翻译成
     * 通用进度事件（{@code diagnosis_node}）交给上下文出口，
     * 任何客户端都从**同一条会话事件流**看到它。
     */
    Tool deepDiagnosis(AccountContext account, Market market,
                       com.jujin.agent.runtime.tool.AbilityContext.EventSink events) {
        return new Tool() {
            @Override public String name() { return "deep_diagnosis"; }
            @Override public String description() {
                return "对股票做**多视角深度诊断**（7 位分析师 + 经理综合 + 辩论 + 风险裁决），"
                    + "返回决策（BUY/OVERWEIGHT/HOLD/UNDERWEIGHT/SELL）、置信度、建议仓位与理由。"
                    + "\n\n成本与档位（重要）："
                    + "\n- depth=light（默认）：21 节点 / 12 次 LLM 调用 / 数十秒 —— 日常跟踪、持仓体检先用它"
                    + "\n- depth=full：39 节点 / 27 次调用（含牛熊与风险辩论）/ 2–5 分钟 —— 只在用户明确要"
                    + "「深挖」「仔细分析」，或 light 结论存疑时用"
                    + "\n  **full 不在这里等结果**：它提交一次 run 并立刻返回 runId，之后用 run_status 查。"
                    + "\n\n一次最多 " + MAX_CODES_PER_CALL + " 只。要先缩小范围请用 batch_score / portfolio_risk。";
            }
            @Override public String whenToUse() { return "要回答「这票值不值得买」；先 light（便宜），存疑再 full"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "codes", Map.of("type", "string",
                        "description", "股票代码，多个用逗号分隔（最多 " + MAX_CODES_PER_CALL + " 只）"),
                    "depth", Map.of("type", "string",
                        "description", "light（默认，便宜快）或 full（最全，慢且贵）",
                        "enum", List.of("light", "full")),
                    "style", Map.of("type", "string",
                        "description", "投资风格覆盖（可选，如 value/momentum/garp/aigu/pullback；不传用账户画像）")),
                    "required", List.of("codes"));
            }

            /**
             * 状态口径（Phase 2d）：
             * <ul>
             *   <li>OK：每个 code 都拿到**完整**结果（light 7/7 位分析师有效；
             *       full 的提交动作全部成功）；</li>
             *   <li>PARTIAL：有可用结果，但至少一个 code 覆盖不足（分析师失败哨兵）
             *       或部分 code 失败；</li>
             *   <li>FAILED：没有可用结果 —— 全部异常/null/降级，或 full 提交失败。</li>
             * </ul>
             *
             * <p>降级（6/7 失败、PM 明说"没资格判断"）**不算成功**：它虽然有 HOLD，
             * 但不是诊断结论，按 FAILED 计；多只里混有降级则整体 PARTIAL。
             */
            @Override public ToolResult invoke(Map<String, Object> args) {
                var codes = parseCodes(args.get("codes"));
                if (codes.isEmpty()) return ToolResult.failed("没有可诊断的代码");
                if (codes.size() > MAX_CODES_PER_CALL) {
                    // 与 web 层同一口径：显式拒绝而非静默截断
                    return ToolResult.failed("一次最多 " + MAX_CODES_PER_CALL + " 只（本次 "
                        + codes.size() + " 只）—— 请先用 batch_score 或 portfolio_risk 缩小范围，"
                        + "或分批调用。");
                }
                String depth = String.valueOf(args.getOrDefault("depth", "light")).trim().toLowerCase();
                boolean full = depth.equals("full");
                String style = args.get("style") == null ? null : String.valueOf(args.get("style")).trim();

                var sb = new StringBuilder();
                sb.append("诊断结果（").append(full ? "full 深挖" : "light 快扫")
                    .append("，账户 ").append(account.accountName()).append("）\n");

                int succeeded = 0;
                int failed = 0;
                int partial = 0;
                for (String code : codes) {
                    sb.append("\n=== ").append(code).append(" ===\n");
                    long t0 = System.currentTimeMillis();
                    try {
                        var listener = progressListener(code, events);
                        if (full) {
                            // 深挖**只能**走 run：不占这一轮，多只各有自己的 runId。
                            // 没有 run 服务时明确拒绝，而不是退回同步 —— 退回同步等于把
                            // "占用本轮数分钟"这件事重新藏起来，正是这次要改掉的东西。
                            if (runs == null) {
                                failed++;
                                sb.append("full 档需要 run 服务，但当前未装配（部署问题）。"
                                    + "可以先用 depth=light 拿到快速结论。\n");
                                continue;
                            }
                            var run = runs.submit(account.accountId(), code, market, style);
                            succeeded++;
                            sb.append("已提交深挖：runId=").append(run.id().value())
                              .append("（").append(code).append("）\n")
                              .append("本轮不等待结果 —— 用 run_status(runId=")
                              .append(run.id().value()).append(") 查进度与结论；")
                              .append("需要全文时用 run_result(runId=")
                              .append(run.id().value()).append(", offset=0, maxChars=4000) 分页取。\n");
                            continue;
                        }
                        // 账户身份从能力上下文往下传 —— 诊断会写账户私有的归因/账本
                        var r = graph.light(account.accountId(), code, market, style, listener);
                        long elapsed = System.currentTimeMillis() - t0;
                        if (r == null) {
                            failed++;
                            sb.append("诊断未返回结果（可能数据不足）—— 不算作「没有风险」\n");
                            continue;
                        }
                        if (r.degraded()) {
                            // 降级结果带 HOLD，但 PM 已明确说"没资格判断"；不能当成功
                            failed++;
                            sb.append(format(r, elapsed));
                            continue;
                        }
                        var coverage = DiagnosisSummary.coverage(r);
                        if (coverage.total() > 0 && coverage.valid() == 0) {
                            // 7 位全废但没被标 degraded：仍然没有可用结论，不能算成功
                            failed++;
                            sb.append(format(r, elapsed))
                              .append("\n没有有效分析师结论，本次不能据此决策。\n");
                            continue;
                        }
                        if (coverage.incomplete()) {
                            // 有结论，计入可用的 succeeded；整体仍因 partial 标 PARTIAL
                            succeeded++;
                            partial++;
                            sb.append(format(r, elapsed))
                              .append("\n分析覆盖不足：").append(coverage.valid()).append('/')
                              .append(coverage.total()).append(" 位分析师有效，结论仅供参考。\n");
                        } else {
                            succeeded++;
                            sb.append(format(r, elapsed));
                        }
                    } catch (Exception e) {
                        long elapsed = System.currentTimeMillis() - t0;
                        LOG.warn("deep_diagnosis 失败 {}: {}", code, e.getMessage());
                        failed++;
                        // 失败要明说，且提示可换档重试 —— 不能返回空结论
                        sb.append("诊断失败（").append(elapsed).append("ms）：")
                            .append(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())
                            .append("\n").append(full
                                ? "可先用 depth=light 试一次，或检查该代码是否有行情/财务数据。"
                                : "该代码可能缺数据；如已确认代码正确，可稍后重试。")
                            .append('\n');
                    }
                }

                String detail = null;
                if (partial > 0) detail = partial + " 只分析覆盖不足";
                if (failed > 0) detail = (detail == null ? "" : detail + "；") + failed + " 只失败";
                ToolStatus status = succeeded == 0
                    ? ToolStatus.FAILED
                    : (failed > 0 || partial > 0 ? ToolStatus.PARTIAL : ToolStatus.OK);
                return new ToolResult(status, sb.toString().trim(), succeeded, failed, detail);
            }
        };
    }

    // ── run_cancel ──────────────────────────────────────────

    /**
     * 取消一次深挖。
     *
     * <p>**2026-11-11 起是真停手**：取消信号会传到图引擎，正在跑的 DAG 在下一个节点边界停下，
     * 后续节点不再发起 LLM 调用。粒度如实说 —— 已经发出的那一次调用会跑完，
     * 所以对外措辞是"停下并作废结果"，不说"立刻掐断"。
     *
     * <p>敏感性标 {@code WRITE}：它改变持久状态。无人值守任务若要允许自我取消，
     * 需把 {@code run_cancel} 加进 {@code ApprovalPolicy.unattended} 的白名单 ——
     * 否则一个跑飞的 run 会一直烧到结束（这是本期已知取舍，等真中断落地再一并处理）。
     */
    Tool runCancel(String accountId) {
        return new Tool() {
            @Override public String name() { return "run_cancel"; }
            @Override public String description() {
                return "取消一次已提交的长任务（如 full 深挖）。"
                    + "注意：它会让任务在**下一个节点边界停下**（已发出的那一次模型调用会跑完），"
                    + "结果作废。";
            }
            @Override public String whenToUse() { return "用户说「算了别跑了」，或提交错了标的时"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.WRITE;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "runId", Map.of("type", "string", "description", "要取消的 runId")),
                    "required", List.of("runId"));
            }

            @Override public ToolResult invoke(Map<String, Object> args) {
                String raw = args.get("runId") == null ? "" : String.valueOf(args.get("runId")).trim();
                if (raw.isEmpty()) return ToolResult.failed("缺少 runId。");
                com.jujin.agent.runtime.run.RunId id;
                try {
                    id = com.jujin.agent.runtime.run.RunId.of(raw);
                } catch (IllegalArgumentException e) {
                    return ToolResult.failed("runId 格式不对：" + e.getMessage());
                }
                var before = runStore.get(id)
                    .filter(h -> accountId != null && accountId.equals(h.accountId()));
                if (before.isEmpty()) return ToolResult.failed("没有这个 run（" + raw + "）。");

                boolean cancelled = runs.cancel(id, accountId, "已取消：agent 按要求停止");
                if (!cancelled) {
                    // 没取消成功必须说清**为什么** —— 已结束的任务不是错误，是既成事实
                    var now = runStore.get(id).orElse(before.get());
                    return ToolResult.failed("没有取消：" + describe(now)
                        + "\n（已结束的任务无法取消）");
                }
                return ToolResult.ok("已取消 run " + id.value() + "：**结果不再采用**。"
                    + "正在跑的任务会在下一个节点边界停下，结论作废。");
            }
        };
    }

    // ── run_status ──────────────────────────────────────────

    /**
     * 查一次 run 的状态/结论。
     *
     * <p>七种状态的措辞**必须彼此可区分**，尤其这三组不能混：
     * 在跑 vs 在排队、自己停的 vs 环境弄死的、没启动 vs 启动后挂了。
     * 把任何一组说成同一件事，模型就会得出错误结论（"失败"去重试一个根本没跑的任务，
     * 或者把"被中断"当成"诊断说没风险"）。
     */
    Tool runStatus(String accountId) {
        return new Tool() {
            @Override public String name() { return "run_status"; }
            @Override public String description() {
                return "查询一次长任务（如 deep_diagnosis 的 full 深挖）的进度与结论。"
                    + "七种状态各有不同含义：排队中 / 执行中 / 已完成 / 失败 / 已取消 / 被中断 / 未启动。";
            }
            @Override public String whenToUse() { return "提交了深挖之后；或想知道上次那次跑完了没"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "runId", Map.of("type", "string", "description", "提交深挖时返回的 runId")),
                    "required", List.of("runId"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                String raw = args.get("runId") == null ? "" : String.valueOf(args.get("runId")).trim();
                if (raw.isEmpty()) return "缺少 runId。";
                com.jujin.agent.runtime.run.RunId id;
                try {
                    id = com.jujin.agent.runtime.run.RunId.of(raw);
                } catch (IllegalArgumentException e) {
                    return "runId 格式不对：" + e.getMessage();
                }
                var found = runStore.get(id)
                    .filter(h -> accountId != null && accountId.equals(h.accountId()));
                if (found.isEmpty()) {
                    return "没有这个 run（" + raw + "）—— 可能已被清理，或 runId 抄错。";
                }
                return describe(found.get())
                    + "\n完整结果用 run_result(runId=" + raw
                    + ", offset=0, maxChars=4000) 分页取；不要把全文塞回上下文。";
            }
        };
    }

    // ── run_result ──────────────────────────────────────────

    /**
     * 按 runId 分页读取完整结果。
     *
     * <p>为什么必须分页：深挖全文可能几万字；一次返回等于把刚省下的上下文又塞回去。
     * 默认 4k、上限 8k，完整正文留在对象存储，工具只取需要的片段。
     */
    Tool runResult(String accountId) {
        return new Tool() {
            @Override public String name() { return "run_result"; }
            @Override public String description() {
                return "按 runId 分页读取长任务的完整结果（默认 4000 字符，单次上限 8000）。"
                    + "完整正文在对象存储，不会一次塞回上下文；按 nextOffset 继续。";
            }
            @Override public String whenToUse() {
                return "run_status 的摘要不够（缺分析师原文/完整计划）时；摘要够用就不要取全文";
            }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "runId", Map.of("type", "string", "description", "run_status 里的 runId"),
                    "offset", Map.of("type", "integer",
                        "description", "从第几个字符开始，默认 0；用返回的 nextOffset 继续"),
                    "maxChars", Map.of("type", "integer",
                        "description", "本次最多取多少字符，默认 4000，上限 8000")),
                    "required", List.of("runId"));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                String raw = args.get("runId") == null ? "" : String.valueOf(args.get("runId")).trim();
                if (raw.isEmpty()) return ToolResult.failed("缺少 runId。");
                com.jujin.agent.runtime.run.RunId id;
                try {
                    id = com.jujin.agent.runtime.run.RunId.of(raw);
                } catch (IllegalArgumentException e) {
                    return ToolResult.failed("runId 格式不对：" + e.getMessage());
                }
                if (runStore == null || runStore.get(id)
                        .filter(h -> accountId != null && accountId.equals(h.accountId())).isEmpty()) {
                    return ToolResult.failed("没有这个 run（" + raw + "）—— 可能已被清理，或 runId 抄错。");
                }
                Integer offset = intArg(args, "offset", 0);
                Integer maxChars = intArg(args, "maxChars",
                    DiagnosisRunService.DEFAULT_RESULT_PAGE_CHARS);
                if (offset == null || maxChars == null) {
                    return ToolResult.failed("offset/maxChars 必须是整数；offset 默认 0，maxChars 默认 "
                        + DiagnosisRunService.DEFAULT_RESULT_PAGE_CHARS + "。");
                }
                if (offset < 0) return ToolResult.failed("offset 不能为负数。");
                if (maxChars < 1) return ToolResult.failed("maxChars 必须大于 0。");
                return ToolResult.ok(runs.resultPage(id, accountId, offset, maxChars));
            }
        };
    }

    /** 缺省值走工具默认；存在但非整数返回 null（显式报错，不静默忽略）。 */
    private static Integer intArg(Map<String, Object> args, String key, int fallback) {
        Object raw = args == null ? null : args.get(key);
        if (raw == null || String.valueOf(raw).isBlank()) return fallback;
        if (raw instanceof Number n) return n.intValue();
        try {
            return Integer.parseInt(String.valueOf(raw).strip());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 一个 run 的人话描述 —— 七态各自的措辞是这条工具的主要价值。 */
    static String describe(com.jujin.agent.runtime.run.RunHandle h) {
        long secs = h.elapsedMillis(java.time.Instant.now()) / 1000;
        String head = "run " + h.id().value() + "（" + h.title() + "）";
        return switch (h.status()) {
            case QUEUED -> head + "：**排队中**，还没开始执行 —— 稍后再查，不要重复提交。";
            case RUNNING -> head + "：**执行中**（" + (h.currentStep() == null ? "准备中" : h.currentStep())
                + "，已完成 " + h.stepsDone() + " 步，已用 " + secs + "s）—— 不要重复提交。";
            case SUCCEEDED -> head + "：**已完成**（耗时 " + secs + "s）\n" + h.summary();
            case FAILED -> head + "：**失败**（耗时 " + secs + "s）—— " + h.error()
                + "\n这不是「没有风险」，是这次没跑出来。";
            case CANCELLED -> head + "：**已取消**（主动停止）—— 不是失败，可重新提交。";
            case INTERRUPTED -> head + "：**被中断**（进程退出或重启打断了它）—— 不是诊断失败，"
                + "也不是「没有风险」，可以重新提交。";
            case SKIPPED -> head + "：**未启动**（" + (h.error() == null ? "前置条件不满足" : h.error())
                + "）—— 它根本没有跑，所以既不是失败，也不能当成任何结论。";
        };
    }

    /** 结果格式化 —— 口径与 run 摘要共用一份，见 {@link DiagnosisSummary}。 */
    private static String format(DiagnosisResult r, long elapsedMs) {
        return DiagnosisSummary.of(r, elapsedMs);
    }

    /**
     * 把 {@code DiagnosisEvent} 翻译成通用进度事件。
     *
     * <p>只发**节点级**信息（node/status/label/progress），不发正文 —— 正文可能几万字，
     * 而进度只需要"到哪了"。正文由最终结果给出。
     */
    private static com.jujin.agent.assess.core.DiagnosisEvent.Listener progressListener(
            String code, com.jujin.agent.runtime.tool.AbilityContext.EventSink events) {
        if (events == null) return null;
        return event -> {
            try {
                var data = new java.util.LinkedHashMap<String, Object>();
                data.put("code", code);
                if (event.node() != null) data.put("node", event.node());
                if (event.status() != null) data.put("status", String.valueOf(event.status()));
                if (event.label() != null) data.put("label", event.label());
                data.put("progress", event.progress());
                events.accept("diagnosis_node", data);
            } catch (RuntimeException ignored) {
                // 进度失败绝不影响诊断本身
            }
        };
    }

    private static List<String> parseCodes(Object raw) {
        var out = new java.util.ArrayList<String>();
        if (raw == null) return out;
        for (String part : String.valueOf(raw).split("[,，、\\s]+")) {
            String c = part.trim();
            if (!c.isEmpty() && !out.contains(c)) out.add(c);
        }
        return out;
    }

    /** 该工具的档位（编排分层收敛用）。 */
    public static CostTier costTier(boolean full) {
        return CostTier.HEAVY;
    }

    // ── get_diagnosis_timing ────────────────────────────────

    /**
     * **诊断为什么慢** —— 把 `node_attribution` 从死数据变成可回答的问题。
     *
     * <p>回答两个不同的问题，所以两段都给：
     * <ol>
     *   <li>**最近一次**哪一步最慢（单次异常）</li>
     *   <li>**跨诊断**平均哪一步最慢（系统性瓶颈）</li>
     * </ol>
     * 处置完全不同：前者看环境/数据，后者要改架构。
     */
    Tool diagnosisTiming(com.jujin.agent.runtime.tool.AbilityContext actx) {
        return new Tool() {
            @Override public String name() { return "get_diagnosis_timing"; }
            @Override public String description() {
                return "查诊断各节点的耗时归因：最近一次的节点明细 + 跨诊断的平均耗时排行。"
                    + "\n\n用于回答「这次诊断为什么慢」「一直慢在哪一步」。"
                    + "\n\n注意：这是**工程耗时**，不是判断质量 —— 判断准不准看 get_track_record。";
            }
            @Override public String whenToUse() {
                return "用户问「为什么这么慢」「卡在哪一步」「诊断耗时多少」时";
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "code", Map.of("type", "string",
                        "description", "只看某只票最近一次诊断（可选；不给则取全局最近一次）")));
            }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.READ; }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                if (attribution == null) {
                    return "耗时归因未装配（部署问题）：AttributionStore 未注入。";
                }
                String code = args.get("code") == null ? null
                    : String.valueOf(args.get("code")).strip();

                String account = actx.accountId();
                var run = attribution.latestRun(account, code);
                if (run.isEmpty()) {
                    return "还没有节点归因记录（" + (code == null || code.isBlank()
                        ? "任何诊断都还没跑过" : "没有 " + code + " 的诊断记录") + "）。";
                }
                var key = run.get();
                var sb = new StringBuilder();
                sb.append("最近一次诊断：").append(key.ticker().isBlank() ? "(未标注)" : key.ticker())
                    .append("｜").append(key.asOf()).append("｜风格 ").append(key.style()).append('\n');

                var nodes = attribution.slowestNodes(account, key.asOf(), key.market(),
                    key.ticker(), key.style(), 8);
                long total = nodes.stream().mapToLong(com.jujin.agent.storage.port.NodeRun::elapsedMs)
                    .sum();
                long failed = nodes.stream()
                    .filter(n -> !n.ok()).count();
                sb.append("节点数 ").append(nodes.size())
                    .append("｜合计 ").append(secs(total));
                if (failed > 0) sb.append("｜**失败 ").append(failed).append(" 个**");
                sb.append("\n\n最慢的几步：\n");
                for (var n : nodes) {
                    sb.append("  ").append(pad(nameOf(n))).append(' ')
                        .append(secs(n.elapsedMs()));
                    if (n.elapsedMs() > 0 && total > 0) {
                        sb.append("（").append(Math.round(n.elapsedMs() * 100.0 / total)).append("%）");
                    }
                    if (!n.ok()) {
                        sb.append("  ❌ ").append(n.error() == null ? "失败（无详情）" : n.error());
                    }
                    sb.append('\n');
                }

                var avg = attribution.avgNodeCost(account, 6);
                int runs = attribution.runCount(account);
                if (runs >= 2 && !avg.isEmpty()) {
                    sb.append("\n跨 ").append(runs).append(" 次诊断的平均耗时排行：\n");
                    for (var c : avg) {
                        sb.append("  ").append(pad(c.label() == null ? c.node() : c.label()))
                            .append(' ').append(secs((long) c.avgMs()))
                            .append("（").append(c.runs()).append(" 次");
                        if (c.failures() > 0) sb.append("，失败 ").append(c.failures());
                        sb.append("）\n");
                    }
                    sb.append("\n单次异常看第一段；**平均榜上的才是系统性瓶颈**，"
                        + "它决定了常规耗时的下限。\n");
                } else if (runs < 2) {
                    sb.append("\n只有 1 次诊断记录，还算不出平均耗时排行 —— "
                        + "单次数字可能只是环境波动，别当成架构结论。\n");
                }

                sb.append("\n（这是**工程耗时**归因；判断准不准看 get_track_record。）");
                return sb.toString();
            }
        };
    }

    private static String nameOf(com.jujin.agent.storage.port.NodeRun n) {
        return n.label() == null || n.label().isBlank() ? n.node() : n.label();
    }

    private static String secs(long ms) {
        return ms >= 1000 ? String.format(java.util.Locale.ROOT, "%.1fs", ms / 1000.0)
            : ms + "ms";
    }

    private static String pad(String s) {
        // 中文按 2 宽度粗算，只为对齐可读
        int w = 0;
        for (int i = 0; i < s.length(); i++) w += s.charAt(i) > 0x2E80 ? 2 : 1;
        var sb = new StringBuilder(s);
        for (int i = w; i < 18; i++) sb.append(' ');
        return sb.toString();
    }

}
