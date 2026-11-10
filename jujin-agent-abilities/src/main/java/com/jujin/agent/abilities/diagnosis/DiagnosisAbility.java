package com.jujin.agent.abilities.diagnosis;

import com.jujin.agent.assess.graph.AnalyseGraph;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Map;
import com.jujin.agent.storage.db.AttributionStore;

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
 *   <li><b>超时不做假承诺</b> —— full 档可能跑几分钟，工具层如实同步等待；
 *       超时/失败把**原因**回给模型，不返回"看起来正常"的空结论。</li>
 * </ol>
 */
public final class DiagnosisAbility implements com.jujin.agent.runtime.tool.Ability {

    private static final Logger LOG = LoggerFactory.getLogger(DiagnosisAbility.class);

    /** 单次工具调用允许的诊断只数（与 web 层 {@code AnalysisLimits.MAX_DIAGNOSIS_CODES} 同口径）。 */
    public static final int MAX_CODES_PER_CALL = 5;

    /** 只依赖端口 —— 具体图挡在接口后面，工具契约才能离线验证。 */
    private final com.jujin.agent.assess.engine.DiagnosisPort graph;

    /** 归因账本（可为 null：测试/未装配时工具降级说明）。 */
    private final com.jujin.agent.storage.db.AttributionStore attribution;

    @Inject
    public DiagnosisAbility(com.jujin.agent.assess.engine.DiagnosisPort port,
                            com.jujin.agent.storage.db.AttributionStore attribution) {
        this.graph = port;
        this.attribution = attribution;
    }

    public DiagnosisAbility(com.jujin.agent.assess.engine.DiagnosisPort port) {
        this(port, null);
    }

    // ── Ability（能力层）────────────────────────────────────
    @Override public String id() { return "diagnosis"; }
    @Override public String name() { return "深度诊断"; }
    @Override public String description() { return "多视角诊断（7 分析师 + 博弈 + 裁决）"; }
    @Override public String whenToUse() { return "要回答「这票值不值得买」时"; }


    @Override public java.util.List<Tool> toolsFor(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        return java.util.List.of(deepDiagnosis(accountOf(ctx), marketOf(ctx), ctx.events()),
            diagnosisTiming(ctx));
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
            @Override public String invoke(Map<String, Object> args) {
                var codes = parseCodes(args.get("codes"));
                if (codes.isEmpty()) return "没有可诊断的代码";
                if (codes.size() > MAX_CODES_PER_CALL) {
                    // 与 web 层同一口径：显式拒绝而非静默截断
                    return "一次最多 " + MAX_CODES_PER_CALL + " 只（本次 " + codes.size()
                        + " 只）—— 请先用 batch_score 或 portfolio_risk 缩小范围，或分批调用。";
                }
                String depth = String.valueOf(args.getOrDefault("depth", "light")).trim().toLowerCase();
                boolean full = depth.equals("full");
                String style = args.get("style") == null ? null : String.valueOf(args.get("style")).trim();

                var sb = new StringBuilder();
                sb.append("诊断结果（").append(full ? "full 深挖" : "light 快扫")
                    .append("，账户 ").append(account.accountName()).append("）\n");

                for (String code : codes) {
                    sb.append("\n=== ").append(code).append(" ===\n");
                    long t0 = System.currentTimeMillis();
                    try {
                        var listener = progressListener(code, events);
                        // 账户身份从能力上下文往下传 —— 诊断会写账户私有的归因/账本
                        var r = full ? graph.full(account.accountId(), code, market, style, listener)
                                     : graph.light(account.accountId(), code, market, style, listener);
                        long elapsed = System.currentTimeMillis() - t0;
                        if (r == null) {
                            sb.append("诊断未返回结果（可能数据不足）—— 不算作「没有风险」\n");
                            continue;
                        }
                        sb.append(format(r, elapsed));
                    } catch (Exception e) {
                        long elapsed = System.currentTimeMillis() - t0;
                        LOG.warn("deep_diagnosis 失败 {}: {}", code, e.getMessage());
                        // 失败要明说，且提示可换档重试 —— 不能返回空结论
                        sb.append("诊断失败（").append(elapsed).append("ms）：")
                            .append(e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())
                            .append("\n").append(full
                                ? "可先用 depth=light 试一次，或检查该代码是否有行情/财务数据。"
                                : "该代码可能缺数据；如已确认代码正确，可稍后重试。")
                            .append('\n');
                    }
                }
                return sb.toString().trim();
            }
        };
    }

    /** 结果格式化：只给决策需要的信息，不贴全文（全文在诊断报告里）。 */
    private static String format(DiagnosisResult r, long elapsedMs) {
        var sb = new StringBuilder();
        sb.append("名称：").append(r.tickerName() == null ? r.ticker() : r.tickerName()).append('\n');
        sb.append("决策：").append(r.decision() == null ? "UNKNOWN" : r.decision().name()).append('\n');
        if (r.confidence() != null) {
            sb.append("置信度：").append(r.confidence().setScale(0, java.math.RoundingMode.HALF_UP))
                .append("%\n");
        }
        if (r.position() != null && r.position().signum() > 0) {
            sb.append("建议仓位：").append(r.position().setScale(0, java.math.RoundingMode.HALF_UP))
                .append("%\n");
        }
        if (r.reasoning() != null && !r.reasoning().isBlank()) {
            String reasoning = r.reasoning().strip();
            sb.append("理由：").append(reasoning.length() > 300
                ? reasoning.substring(0, 300) + "…" : reasoning).append('\n');
        }
        if (r.risk() != null && !r.risk().isBlank()) {
            sb.append("核心风险：").append(r.risk().strip()).append('\n');
        }
        if (r.exitPlan() != null && !r.exitPlan().isBlank()) {
            sb.append("退出计划：").append(r.exitPlan().strip()).append('\n');
        }
        sb.append("耗时：").append(elapsedMs).append("ms");
        return sb.toString();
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
            @Override public String invoke(Map<String, Object> args) {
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
