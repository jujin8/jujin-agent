package com.jujin.agent.abilities.diagnosis;

import com.jujin.agent.assess.run.DiagnosisRunService;
import com.jujin.agent.assess.store.DiagnosisStorePort;
import com.jujin.agent.assess.run.DiagnosisSummary;

import com.jujin.agent.assess.assembly.AnalyseGraph;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.Market;
import com.jujin.agent.runtime.core.CostTier;
import com.jujin.agent.runtime.core.ToolStatus;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import com.jujin.agent.ledger.port.AttributionStorePort;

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
    private final com.jujin.agent.ledger.port.AttributionStorePort attribution;

    /**
     * 深挖的 run 服务。**为 null 时 full 直接不可用**（明确拒绝，不退回同步）。
     *
     * <p>为什么不留同步退化：那会把"占用整轮数分钟"重新变成一条可选路径，
     * 而这次改动的全部价值就是消掉它。缺口宁可显式报出来。
     */
    private final DiagnosisRunService runs;

    /** 诊断历史的只读端口；为 null 时历史工具明确报未装配，不影响诊断本身。 */
    private final DiagnosisStorePort history;

    /** agent 模式额外给 PM 的联网工具；null 时只用内置工具。 */
    private final com.jujin.agent.abilities.web.WebAbility web;

    /** agent 模式只在 local 运行；cloud 由运维/长任务系统负责。 */
    private final com.jujin.agent.runtime.config.HostProfile host;

    @Inject
    public DiagnosisAbility(com.jujin.agent.assess.engine.DiagnosisPort port,
                            com.jujin.agent.ledger.port.AttributionStorePort attribution,
                            DiagnosisRunService runs,
                            DiagnosisStorePort history,
                            com.jujin.agent.abilities.web.WebAbility web,
                            com.jujin.agent.runtime.config.HostProfile host) {
        this.graph = port;
        this.attribution = attribution;
        this.runs = runs;
        this.history = history;
        this.web = web;
        this.host = host == null ? com.jujin.agent.runtime.config.HostProfile.local() : host;
    }

    /** 无历史存储（测试/离线）：get_diagnosis_history 明确报未装配。 */
    public DiagnosisAbility(com.jujin.agent.assess.engine.DiagnosisPort port,
                            com.jujin.agent.ledger.port.AttributionStorePort attribution,
                            DiagnosisRunService runs,
                            DiagnosisStorePort history) {
        this(port, attribution, runs, history, null,
            com.jujin.agent.runtime.config.HostProfile.local());
    }

    /** 无历史存储（测试/离线）：get_diagnosis_history 明确报未装配。 */
    public DiagnosisAbility(com.jujin.agent.assess.engine.DiagnosisPort port,
                            com.jujin.agent.ledger.port.AttributionStorePort attribution,
                            DiagnosisRunService runs) {
        this(port, attribution, runs, null, null,
            com.jujin.agent.runtime.config.HostProfile.local());
    }

    /** 无 run 服务（测试/离线）：full 退回同步，并在输出里明说。 */
    public DiagnosisAbility(com.jujin.agent.assess.engine.DiagnosisPort port,
                            com.jujin.agent.ledger.port.AttributionStorePort attribution) {
        this(port, attribution, null, null, null,
            com.jujin.agent.runtime.config.HostProfile.local());
    }

    public DiagnosisAbility(com.jujin.agent.assess.engine.DiagnosisPort port) {
        this(port, null, null, null, null,
            com.jujin.agent.runtime.config.HostProfile.local());
    }

    // ── Ability（能力层）────────────────────────────────────
    @Override public String id() { return "diagnosis"; }
    @Override public String name() { return "深度诊断"; }
    @Override public String description() { return "多视角诊断（7 分析师 + 博弈 + 裁决）"; }
    @Override public String whenToUse() { return "要回答「这票值不值得买」时"; }

    @Override public java.util.List<Tool> toolsFor(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        var base = new java.util.ArrayList<Tool>();
        base.add(deepDiagnosis(com.jujin.agent.abilities.support.AbilityContexts.accountOf(ctx),
            com.jujin.agent.abilities.support.AbilityContexts.marketOf(ctx), ctx.events(), ctx));
        base.add(diagnosisTiming(ctx));
        base.add(diagnosisHistory(ctx));
        return java.util.List.copyOf(base);
    }

    Tool deepDiagnosis(AccountContext account, Market market) {
        return deepDiagnosis(account, market,
            com.jujin.agent.runtime.tool.AbilityContext.EventSink.NOOP, null);
    }

    Tool deepDiagnosis(AccountContext account, Market market,
                       com.jujin.agent.runtime.tool.AbilityContext.EventSink events) {
        return deepDiagnosis(account, market, events, null);
    }

    /**
     * 带进度出口的版本 —— **这是 agent 模式的诊断进度来源**。
     *
     * <p>旧路的进度靠前端订阅一条独立 SSE（`/api/analysis/{code}/stream`），
     * 于是"进度"只有网页端能看到，TUI 看不到。现在把 {@code DiagnosisEvent} 翻译成
     * 通用进度事件（`diagnosis_node`）交给上下文出口，
     * 任何客户端都从**同一条会话事件流**看到它。
     */
    Tool deepDiagnosis(AccountContext account, Market market,
                       com.jujin.agent.runtime.tool.AbilityContext.EventSink events,
                       com.jujin.agent.runtime.tool.AbilityContext abilityCtx) {
        return new Tool() {
            @Override public String name() { return "deep_diagnosis"; }
            @Override public String description() {
                return "对股票做**多视角深度诊断**（7 位分析师 + 经理综合 + 辩论 + 风险裁决），"
                    + "返回决策（BUY/OVERWEIGHT/HOLD/UNDERWEIGHT/SELL）、置信度、建议仓位与理由。"
                    + "\n\n成本与档位（重要）："
                    + "\n- depth=light（默认）：21 节点 / 12 次 LLM 调用 / 数十秒 —— 日常跟踪、持仓体检先用它"
                    + "\n- depth=full：39 节点 / 27 次调用（含牛熊与风险辩论）/ 2–5 分钟 —— 只在用户明确要"
                    + "「深挖」「仔细分析」，或 light 结论存疑时用"
                    + "\n- depth=agent：PM 自主决定问哪些分析师/是否联网，轮次不固定、成本最高；"
                    + "只支持 1 只代码，**不查缓存、不写诊断历史**（过程不可复现）"
                    + "\n  **full/agent 都不在这里等结果**：提交一次 run 并立刻返回 runId，之后用 get_task_status 查。"
                    + "\n\n一次最多 " + MAX_CODES_PER_CALL + " 只。要先缩小范围请用 screen_stocks(codes=...) / portfolio_risk。";
            }
            @Override public String whenToUse() {
                return "要回答「这票值不值得买」；先 light（便宜），存疑再 full；"
                    + "只有用户明确要「让步进/PM 自己深挖」且接受更贵更慢时才用 agent";
            }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "codes", Map.of("type", "string",
                        "description", "股票代码，多个用逗号分隔（最多 " + MAX_CODES_PER_CALL + " 只）"),
                    "depth", Map.of("type", "string",
                        "description", "light（默认，便宜快）、full（固定 DAG 深挖）"
                            + "或 agent（PM 自主选择，1 只、最贵、异步）",
                        "enum", List.of("light", "full", "agent")),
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
                        + codes.size() + " 只）—— 请先用 screen_stocks(codes=...) 或 portfolio_risk 缩小范围，"
                        + "或分批调用。");
                }
                String depth = String.valueOf(args.getOrDefault("depth", "light")).trim().toLowerCase();
                boolean full = depth.equals("full");
                boolean agent = depth.equals("agent");
                String style = args.get("style") == null ? null : String.valueOf(args.get("style")).trim();

                var sb = new StringBuilder();
                sb.append("诊断结果（").append(agent ? "agent 探索" : full ? "full 深挖" : "light 快扫")
                    .append("，账户 ").append(account.accountName()).append("）\n");

                int succeeded = 0;
                int failed = 0;
                int partial = 0;
                for (String code : codes) {
                    sb.append("\n=== ").append(code).append(" ===\n");
                    long t0 = System.currentTimeMillis();
                    try {
                        var listener = progressListener(code, events);
                        if (agent) {
                            if (codes.size() > 1) {
                                failed++;
                                sb.append("agent 模式一次只支持 1 只代码；请先缩小到单只，"
                                    + "或改用 depth=light/full 批量。\n");
                                continue;
                            }
                            if (runs == null) {
                                failed++;
                                sb.append("agent 档需要 run 服务，但当前未装配（部署问题）。\n");
                                continue;
                            }
                            if (!host.isLocal()) {
                                failed++;
                                sb.append("agent 模式只在 local 版可用；cloud 请用 depth=full。\n");
                                continue;
                            }
                            try {
                                var run = runs.submitAgent(account.accountId(), code, market, style,
                                    web == null || abilityCtx == null ? null
                                        : (registry, ledger) -> registry.registerAll(
                                            web.toolsFor(abilityCtx, ledger)));
                                succeeded++;
                                sb.append("已提交 agent 诊断：runId=").append(run.id().value())
                                  .append("（").append(code).append("）\n")
                                  .append("本轮不等待结果 —— 用 get_task_status(runId=")
                                  .append(run.id().value()).append(") 查进度与结论；")
                                  .append("需要全文时用 get_task_result(runId=")
                                  .append(run.id().value()).append(", offset=0, maxChars=4000) 分页取。\n")
                                  .append("agent 过程不查/不写诊断缓存，也不落诊断历史表。\n");
                            } catch (RuntimeException e) {
                                failed++;
                                sb.append("agent 诊断提交失败：")
                                  .append(e.getMessage() == null
                                      ? e.getClass().getSimpleName() : e.getMessage()).append('\n');
                            }
                            continue;
                        }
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
                              .append("本轮不等待结果 —— 用 get_task_status(runId=")
                              .append(run.id().value()).append(") 查进度与结论；")
                              .append("需要全文时用 get_task_result(runId=")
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

    /** 一个 run 的人话描述 —— 七态各自的措辞是这条工具的主要价值。 */
    public static String describe(com.jujin.agent.runtime.run.RunHandle h) {
        return com.jujin.agent.assess.run.RunDescription.describe(h);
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

    // ── get_diagnosis_history ───────────────────────────────

    /**
     * **读取已保存的诊断评级** —— 历史是事实，不是新判断。
     *
     * <p>它解决的是"上次怎么看/最近评级变了吗/为什么降级"这类问题：重跑
     * {@code deep_diagnosis} 要分钟级 + LLM 成本，而答案早就在本地历史里。
     */
    Tool diagnosisHistory(com.jujin.agent.runtime.tool.AbilityContext actx) {
        return new Tool() {
            @Override public String name() { return "get_diagnosis_history"; }
            @Override public String description() {
                return "读取已保存的诊断评级（**不重跑诊断**）：日期、BUY/OVERWEIGHT/HOLD/"
                    + "UNDERWEIGHT/SELL、置信度/校准、仓位、风格、报告质量与降级原因。"
                    + "\n\n**这是历史结论，不是当前建议**：要最新判断用 deep_diagnosis，"
                    + "复盘准不准用 get_track_record。";
            }
            @Override public String whenToUse() {
                return "用户问「上次诊断怎么看/最近评级/为什么降级/之前的结论是什么」时；"
                    + "不要为了这个重跑 deep_diagnosis";
            }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() {
                return com.jujin.agent.runtime.core.Sensitivity.READ;
            }
            @Override public com.jujin.agent.runtime.core.ToolFreshness freshness() {
                return com.jujin.agent.runtime.core.ToolFreshness.DAILY;
            }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "code", Map.of("type", "string",
                        "description", "6 位 A 股代码（可选；不给则看最近全部股票）"),
                    "style", Map.of("type", "string",
                        "description", "投资风格（可选，如 value/momentum）"),
                    "limit", Map.of("type", "integer",
                        "description", "最多返回几条（默认 5，最大 20）"),
                    "days", Map.of("type", "integer",
                        "description", "不给 code 时回看最近多少天（默认 30，最大 3650）")));
            }
            @Override public ToolResult invoke(Map<String, Object> args) {
                return historyResult(actx, args);
            }
        };
    }

    private ToolResult historyResult(com.jujin.agent.runtime.tool.AbilityContext actx,
                                     Map<String, Object> args) {
        if (history == null) {
            return ToolResult.failed("诊断历史未装配（部署问题）：DiagnosisStorePort 未注入。");
        }
        String code = text(args.get("code"));
        String style = text(args.get("style"));
        int limit = intArg(args, "limit", 5);
        if (limit < 1) return ToolResult.failed("limit 必须 >= 1。");
        if (limit > 20) limit = 20;

        List<Map<String, Object>> rows;
        String scope;
        if (code != null) {
            rows = history.loadRecent(actx.accountId(), code, Market.detect(code), style, limit);
            scope = code;
        } else {
            int days = intArg(args, "days", 30);
            if (days < 1) return ToolResult.failed("days 必须 >= 1。");
            if (days > 3650) days = 3650;
            var to = LocalDate.now();
            rows = history.queryRange(actx.accountId(), to.minusDays(days), to, limit);
            if (style != null) {
                String want = style.toLowerCase(Locale.ROOT);
                rows = rows.stream()
                    .filter(r -> want.equalsIgnoreCase(str(r.get("investStyle"))))
                    .toList();
            }
            scope = "最近 " + days + " 天";
        }
        if (rows == null || rows.isEmpty()) {
            return ToolResult.ok(code == null
                ? "最近 " + intArg(args, "days", 30) + " 天没有诊断历史。"
                    + "要新结论用 deep_diagnosis；历史为空不代表「没有风险」。"
                : "没有 " + code + " 的诊断历史。要新结论用 deep_diagnosis；"
                    + "从未诊断过时，历史为空不代表「没有风险」。");
        }

        var sb = new StringBuilder("诊断历史（账户 ").append(actx.accountName())
            .append("｜").append(scope).append("｜最近 ").append(rows.size()).append(" 条）\n");
        for (var row : rows) {
            String rowCode = str(row.get("code"));
            String rowName = str(row.get("name"));
            sb.append("- ").append(str(row.get("date")) == null ? "?" : str(row.get("date")))
                .append(' ').append(rowCode == null ? "?" : rowCode);
            if (rowName != null && !rowName.isBlank() && !rowName.equals(rowCode)) {
                sb.append(' ').append(rowName);
            }
            sb.append(' ').append(str(row.get("decision")) == null
                ? "UNKNOWN" : str(row.get("decision")));

            Integer confidence = asInt(row.get("confidence"));
            Integer calibrated = asInt(row.get("calibratedConfidence"));
            Integer samples = asInt(row.get("calibrationSamples"));
            if (confidence != null) {
                sb.append("｜置信 ").append(confidence).append('%');
                if (calibrated != null && !calibrated.equals(confidence)) {
                    sb.append("（校准 ").append(calibrated).append('%');
                    if (samples != null && samples > 0) sb.append("，样本 ").append(samples);
                    sb.append("）");
                }
            }
            Integer position = asInt(row.get("position"));
            if (position != null) sb.append("｜仓位 ").append(position).append('%');
            String rowStyle = str(row.get("investStyle"));
            if (rowStyle != null && !rowStyle.isBlank()) sb.append("｜风格 ").append(rowStyle);
            sb.append("｜质量 ").append(qualityOf(row));
            String degradedReason = str(row.get("degradedReason"));
            if (degradedReason != null && !degradedReason.isBlank()) {
                sb.append("｜降级：").append(shorten(degradedReason, 80));
            }
            sb.append('\n');
            String reasoning = str(row.get("reasoning"));
            if (reasoning != null && !reasoning.isBlank()) {
                sb.append("  理由：").append(shorten(reasoning, 120)).append('\n');
            }
        }
        sb.append("\n历史是当时结论，不是当前建议；要最新判断用 deep_diagnosis，"
            + "复盘准不准用 get_track_record。");
        return ToolResult.ok(sb.toString());
    }

    /** 历史条目的质量等级：降级优先；有分析师报告时按覆盖率折算（与 DecisionQuality 同口径）。 */
    private static String qualityOf(Map<String, Object> row) {
        Object degraded = row.get("degraded");
        if (Boolean.TRUE.equals(degraded)
            || "true".equalsIgnoreCase(String.valueOf(degraded))) {
            return "DEGRADED";
        }
        Object reports = row.get("analystReports");
        if (reports == null) return "—";
        try {
            var arr = com.jujin.freeway.commons.json.JsonUtils.parseArray(String.valueOf(reports));
            int coverage = 0;
            for (int i = 0; i < arr.size(); i++) {
                var o = arr.getObject(i);
                if (o == null) continue;
                Integer c = o.getInt("confidence");
                String summary = o.getString("summary");
                if (c != null && c > 0 && summary != null && !summary.isBlank()) coverage++;
            }
            int expected = com.jujin.agent.assess.core.DecisionQuality.EXPECTED_ANALYSTS;
            if (coverage == 0) return "FAILED";
            return coverage >= expected ? "OK" : "PARTIAL(" + coverage + "/" + expected + ")";
        } catch (RuntimeException e) {
            return "—";
        }
    }

    private static String text(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).strip();
        return s.isEmpty() ? null : s;
    }

    private static String str(Object raw) {
        return raw == null ? null : String.valueOf(raw);
    }

    private static int intArg(Map<String, Object> args, String key, int def) {
        Object raw = args.get(key);
        if (raw instanceof Number n) return n.intValue();
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.strip());
            } catch (NumberFormatException ignored) {
                // 落回默认值：工具不应因一个坏参数 500
            }
        }
        return def;
    }

    private static Integer asInt(Object raw) {
        if (raw instanceof Number n) return n.intValue();
        if (raw instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.strip());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static String shorten(String s, int max) {
        String oneLine = s.replace('\n', ' ').replace('\r', ' ').strip();
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max) + "…";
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
