package com.jujin.agent.assess.agent;

import com.jujin.agent.assess.core.ConfidenceCalibrationService;
import com.jujin.agent.assess.core.RoleCatalog;
import com.jujin.agent.assess.core.Texts;

import com.jujin.agent.assess.analyst.Analyst;
import com.jujin.agent.assess.contract.PmOutput;
import com.jujin.agent.assess.core.DiagnosisEvent;
import com.jujin.agent.assess.core.DiagnosisResult;
import com.jujin.agent.assess.core.KEY;
import com.jujin.agent.assess.core.NodeOutput;
import com.jujin.agent.assess.core.ToolSpecs;
import com.jujin.agent.assess.llm.LlmClient;
import com.jujin.agent.assess.manager.ResearchManager;
import com.jujin.agent.assess.node.DataAssembler;
import com.jujin.agent.assess.node.ResultAssembler;
import com.jujin.agent.assess.render.AgentPrompts;
import com.jujin.agent.assess.runtime.LlmAgentModel;
import com.jujin.agent.storage.evidence.EvidenceGateway;
import com.jujin.agent.storage.evidence.EvidenceLedger;
import com.jujin.agent.storage.evidence.EvidenceQuery;
import com.jujin.agent.storage.evidence.EvidenceScope;
import com.jujin.agent.indicators.TechnicalSummary;
import com.jujin.agent.runtime.loop.AgentLoop;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.ioc.annotation.Inject;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * **agent 模式的诊断** —— 入口交给 PM，节点由它自己按需打开。
 *
 * <h2>与 DAG 的关系</h2>
 * 不是替代，是并存：DAG 仍是"固定顺序、结构化输出"的那一档（生产 / 批量 / 回测 / 可回放），
 * 这里只多出第三种 mode（{@code mode=agent}），用于"这只票值不值得深挖、要挖哪儿"由模型判断的场景。
 *
 * <p>复用的部分：数据采集（同一份 {@link DataAssembler}）、分析师本体与当日缓存
 * （{@link Analyst#analyze} / {@link Analyst#ask}）、经理那套请求级工具面
 * （{@link ResearchManager#toolsFor}）、结果装配（{@link ResultAssembler}）。
 * 新写的只有三件：
 * <ol>
 *   <li>{@code run_analyst} 工具 —— 把一个维度"完整跑一遍"并回灌给模型（缓存命中则近乎免费）；</li>
 *   <li>**咨询账本** —— 问了谁、跳了谁，作为一条 SSE 事件 + 日志留下（否则完整性无从判断）；</li>
 *   <li>把 PM 的最终 JSON 映射成 {@link DiagnosisResult}（与 DAG 的 PM 同一套字段与护栏）。</li>
 * </ol>
 *
 * <h2>为什么单独一个包</h2>
 * 它同时依赖 {@code node}（数据采集/结果装配）和 {@code manager}（请求级工具面）。
 * 放在这两个包里的任何一个都会造出包级环（{@code check-cycles.sh} 当场红），
 * 所以按"下沉/独立"的惯例单开 {@code assess.agent}：只被装配层使用，不回流。
 */
public final class AgentDiagnosis {

    private static final Logger LOG = LoggerFactory.getLogger(AgentDiagnosis.class);

    /** 单次诊断允许完整跑分析师的总次数；定向追问由 ask_analyst 的 3 次预算管理。 */
    static final int MAX_CONSULTS = 8;
    /** 循环轮数：比经理多给几轮 —— 它还要"先看谁、再看什么"。 */
    static final int MAX_TURNS = 8;
    static final int MAX_TOOL_CALLS_PER_TURN = 4;

    static final String NODE_COLLECT = "collect";
    static final String NODE_PM = "pm";
    static final String LABEL_COLLECT = "数据采集";
    static final String LABEL_PM = "最终决策";
    static final int PM_PROGRESS = 95;

    private final LlmClient thinkingLlm;
    private final ResearchManager manager;
    private final DataAssembler collector;
    /** 结构化取数（market:data）走网关 —— 与联网工具同一套契约与证据编号。 */
    private final EvidenceGateway evidenceGateway;
    private final Map<String, Analyst> analysts;
    /** 辩论轮数为 0：agent 模式没有固定辩论，传进去只会去找不存在的键。 */
    private final ResultAssembler resultAssembler = new ResultAssembler(0, 0);
    private final ConfidenceCalibrationService calibration;

    @Inject
    public AgentDiagnosis(@Inject("thinking") LlmClient thinkingLlm,
                          ResearchManager manager,
                          DataAssembler collector,
                          EvidenceGateway evidenceGateway,
                          List<Analyst> analysts,
                          ConfidenceCalibrationService calibration) {
        this.thinkingLlm = thinkingLlm;
        this.manager = manager;
        this.collector = collector;
        this.evidenceGateway = evidenceGateway;
        this.calibration = calibration == null
            ? new ConfidenceCalibrationService() : calibration;
        var m = new LinkedHashMap<String, Analyst>();
        for (var a : analysts) {
            RoleCatalog.STANDARD.validateAnalystRole(a.role());
            m.put(a.role(), a);
        }
        this.analysts = Map.copyOf(m);
    }

    /** 旧测试/离线构造：不接历史校准。 */
    public AgentDiagnosis(LlmClient thinkingLlm, ResearchManager manager,
                          DataAssembler collector, EvidenceGateway evidenceGateway,
                          List<Analyst> analysts) {
        this(thinkingLlm, manager, collector, evidenceGateway, analysts,
            new ConfidenceCalibrationService());
    }

    /**
     * 一次 agent 诊断。同步返回结果（SSE 端点直接用它，不进 run）。
     *
     * @param extraTools 额外的工具面（联网检索等），由**交付层**注入 —— assess 不认识
     *                   abilities/content，给 PM 什么能力属于装配决策。传 null 表示只给内置工具。
     *                   **同时交出 run 级证据账本**：工具用它给证据编号，编号跨调用连续。
     */
    public DiagnosisResult diagnose(String accountId, String code, Market market,
                                    DiagnosisEvent.Listener listener, String styleId,
                                    java.util.function.BiConsumer<com.jujin.agent.runtime.tool.ToolRegistry,
                                        EvidenceLedger> extraTools) {
        long t0 = System.currentTimeMillis();
        String style = styleId == null || styleId.isBlank() ? "value" : styleId;
        var ctx = FlowContext.of();
        ctx.put(KEY.ACCOUNT_ID, accountId);
        ctx.put(KEY.CODE, code);
        ctx.put(KEY.MARKET, market);
        ctx.put(KEY.INVEST_STYLE_ID, style);
        if (listener != null) ctx.put(KEY.LISTENER, listener);

        // 1) 数据采集 —— 复用 DAG 的节点，保证两种模式看到的是同一份数据
        emit(ctx, DiagnosisEvent.start(NODE_COLLECT, LABEL_COLLECT, 8));
        collector.accept(ctx, null);
        String collected = NodeOutput.output(ctx, NODE_COLLECT);
        emit(ctx, DiagnosisEvent.done(NODE_COLLECT, LABEL_COLLECT, 8, "neutral",
            collected == null ? "" : collected));
        if (ctx.isStopped()) {
            PmOutput.commitError(ctx, ctx.getAs(KEY.error(NODE_COLLECT)));
            return resultAssembler.build(code, ctx, "agent");
        }

        // 2) PM 自己决定问谁
        var ledger = new Ledger();
        var evidence = new EvidenceLedger();
        DiagnosisResult result;
        try {
            var registry = registryFor(ctx, code, market, ledger, evidence, extraTools);
            var briefing = AgentPrompts.briefing(code, ctx.getAs(KEY.NAME), market,
                LocalDate.now().toString(), style, snapshot(ctx), roster(market));
            var model = new LlmAgentModel(thinkingLlm, AgentPrompts.pmAgentSystem(market));
            var loop = new AgentLoop(MAX_TURNS, MAX_TOOL_CALLS_PER_TURN,
                toolLog(), ResearchManager.TOOL_APPROVAL);
            var outcome = loop.run(model, registry, briefing);

            JsonObject decision = parse(outcome.finalText());
            if (decision == null) {
                // 循环结束仍不是 JSON：要一次结构化输出（与经理同一条兜底语义）
                LOG.warn("[agent] PM 未给出 JSON（stop={}，{} 轮 / {} 次工具）—— 改走结构化兜底",
                    outcome.stop(), outcome.turns(), outcome.toolCalls());
                decision = thinkingLlm.chatStructured(AgentPrompts.pmAgentSystem(market),
                    AgentPrompts.strictJson(briefing));
            }
            commit(ctx, decision);
            LOG.info("[agent] PM 决策完成 {}（{} ms，{} 轮 / {} 次工具，咨询 {} 次：{}）",
                code, System.currentTimeMillis() - t0, outcome.turns(), outcome.toolCalls(),
                ledger.count, ledger.text());
        } catch (Exception e) {
            LOG.error("[agent] PM 失败 {}", code, e);
            PmOutput.commitError(ctx, e.getMessage());
        }
        emit(ctx, DiagnosisEvent.done(NODE_PM, LABEL_PM, PM_PROGRESS, "neutral",
            ctx.<String>getOrDefault(KEY.PM_REASONING, "")));
        // 咨询账本：单独一条事件 —— 否则"PM 用 2 个维度就下了结论"在界面上看不出来
        emit(ctx, DiagnosisEvent.done("pm_consult", "PM 咨询轨迹", PM_PROGRESS, "neutral",
            ledger.text()));
        // 证据账本：本次引用了哪些外部证据 —— 与咨询轨迹分开，一个是"问了谁"，一个是"看了什么"
        emit(ctx, DiagnosisEvent.done("pm_evidence", "证据来源", PM_PROGRESS, "neutral",
            evidence.summary()));
        LOG.info("[agent] 证据账本 {} 条：{}", evidence.size(), evidence.summary());
        result = resultAssembler.build(code, ctx, "agent");
        return result;
    }

    /**
     * 组装 PM 的工具面：经理那套（新闻/资金/深挖/追问）+ 咨询 + 装配层给的额外能力。
     *
     * <p>额外能力（联网检索/抓网页）**由装配层决定给不给** —— 与"能力全面放开、限制放在
     * 权限维度"一致：不在 assess 里替 PM 预先筛掉"它不该用的工具"，也不替它决定要不要用。
     */
    com.jujin.agent.runtime.tool.ToolRegistry registryFor(
            FlowContext ctx, String code, Market market, Ledger ledger,
            EvidenceLedger evidence,
            java.util.function.BiConsumer<com.jujin.agent.runtime.tool.ToolRegistry,
                EvidenceLedger> extraTools) {
        var registry = manager.toolsFor(ctx, code, market,
                ctx.<com.jujin.agent.market.store.DataSession>getAs(KEY.DATA_SESSION))
            .register(runAnalystTool(ctx, ledger))
            .register(marketDataTool(ctx, evidenceGateway, evidence, code, market));
        if (extraTools != null) extraTools.accept(registry, evidence);
        return registry;
    }

    /**
     * 工具调用日志 —— 只记"调了什么、成没成"，不记参数（参数里可能带长查询词）。
     *
     * <p>为什么必须有：PM 用了哪些工具是"它有没有自主研究"的唯一现场证据。
     * 首版把 sink 写成空实现，结果跑完只知道"6 次工具调用"，说不出是哪六个。
     */
    private static java.util.function.Consumer<com.jujin.agent.runtime.core.AgentEvent> toolLog() {
        return e -> {
            if (e instanceof com.jujin.agent.runtime.core.AgentEvent.ToolFinished f) {
                LOG.info("[agent tool] {} → {}", f.toolName(), f.ok() ? "ok" : "failed");
            } else if (e instanceof com.jujin.agent.runtime.core.AgentEvent.ToolStarted st) {
                LOG.info("[agent tool] {} 开始", st.toolName());
            }
        };
    }

    // ── get_market_data（结构化取数）─────────────────────────

    /**
     * **结构化取数**工具 —— 让 PM 能直接要"这只票的 K 线/财务/资金/公告"，
     * 而不是只能靠联网搜或问分析师。
     *
     * <p>走 `market:data` 源（`DataSpec` + `TopicDataResolver`）：命中本地缓存就是本地数据，
     * 未命中才走网络 —— 与分析师取数同一条路径，不另开一套。
     *
     * <p>topic 用系统里的枚举名（`KLINE_DAILY` / `FINANCIALS` / `FUND_FLOW` / `POLICY` …），
     * 公告则用业务叫法 `ANNOUNCEMENTS`（源里映射到 `POLICY`）。
     */
    private com.jujin.agent.runtime.tool.Tool marketDataTool(
            FlowContext ctx, EvidenceGateway gateway, EvidenceLedger ledger,
            String defaultCode, Market market) {
        return com.jujin.agent.assess.core.ToolSpecs.tool("get_market_data",
            "Read STRUCTURED data for one stock from our own store (kline / financials / news / "
                + "fund flow / announcements / margin …). Use this for exact numbers instead of "
                + "searching the web. topic is a system enum: QUOTE|KLINE_DAILY|KLINE_WEEKLY|"
                + "KLINE_MONTHLY|NEWS|FINANCIALS|SENTIMENT|FUND_FLOW|SIGNALS|INDUSTRY|POLICY|"
                + "ANNOUNCEMENTS|LIMIT_UP|HOT_STOCKS|MARGIN.",
            com.jujin.agent.runtime.core.Sensitivity.READ,
            Map.of("topic", Map.of("type", "string",
                    "description", "数据主题（系统枚举，见说明；公告可用 ANNOUNCEMENTS）"),
                "code", Map.of("type", "string", "description", "股票代码（可选，默认当前标的）"),
                "freshness", Map.of("type", "string",
                    "description", "新鲜度（可选）：REALTIME|INTRADAY|DAILY|NEWS_CYCLE|FUNDAMENTAL|STABLE")),
            List.of("topic"),
            args -> readMarketData(ctx, gateway, ledger, defaultCode, market, args));
    }

    private String readMarketData(FlowContext ctx, EvidenceGateway gateway, EvidenceLedger ledger,
                                  String defaultCode, Market market, Map<String, Object> args) {
        String topic = String.valueOf(args.getOrDefault("topic", "")).strip();
        if (topic.isEmpty()) return "需要 topic（如 KLINE_DAILY / FINANCIALS / FUND_FLOW / ANNOUNCEMENTS）。";
        String code = String.valueOf(args.getOrDefault("code", defaultCode)).strip();
        var structured = new LinkedHashMap<String, String>();
        structured.put("code", code);
        structured.put("topic", topic);
        var fresh = args.get("freshness");
        if (fresh != null && !String.valueOf(fresh).isBlank()) {
            structured.put("freshness", String.valueOf(fresh).strip());
        }
        var scope = new EvidenceScope(ctx.getAs(KEY.ACCOUNT_ID), market,
            ctx.getAs(KEY.BACKTEST_DATE), "tool:market");
        var r = gateway.retrieve("market:data", new EvidenceQuery(null, structured, 0),
            scope, ledger);

        return switch (r.status()) {
            case OK -> formatMarket(r, code, topic);
            case EMPTY -> "没有取到 " + topic + " 数据：" + (r.note() == null ? "本地没有" : r.note());
            case NOT_CONFIGURED -> "结构化数据源未就绪：" + r.note();
            default -> "取数失败（" + r.status() + "）：" + r.note();
        };
    }

    private static String formatMarket(
            com.jujin.agent.storage.evidence.EvidenceResult r, String code, String topic) {
        var sb = new StringBuilder();
        sb.append("【本地结构化数据】").append(code).append(" · ").append(topic)
          .append(" · 共 ").append(r.items().size()).append(" 条（引用时用 [E#]）\n");
        for (var e : r.items()) {
            sb.append('\n').append("[").append(label(e)).append("] ").append(e.title()).append('\n');
            if (e.dated() != null) sb.append("   日期：").append(e.dated()).append('\n');
            if (e.authority() != null) sb.append("   ").append(e.authority()).append('\n');
            sb.append("   ").append(e.text()).append('\n');
        }
        return sb.toString().trim();
    }

    private static String label(com.jujin.agent.storage.evidence.Evidence e) {
        return e.id() == null || e.id().isBlank() ? "E1" : e.id();
    }

    // ── 咨询 ─────────────────────────────────────────────────

    private com.jujin.agent.runtime.tool.Tool runAnalystTool(FlowContext ctx, Ledger ledger) {
        return ToolSpecs.tool("run_analyst",
            "Run ONE analyst's full analysis and get their conclusion (cached per day). "
                + "This is how you open a node. Skip what you don't need — but say why. "
                + "For a focused follow-up, use ask_analyst instead. "
                + "Budget: " + MAX_CONSULTS + " full analyst runs per diagnosis.",
            com.jujin.agent.runtime.core.Sensitivity.READ,
            Map.of("role", Map.of("type", "string",
                    "description", "Analyst role: " + String.join("|", availableRoles(ctx.getAs(KEY.MARKET))))),
            List.of("role"),
            args -> runAnalyst(ctx, ledger, args));
    }

    /** 包内可见：可单独测"完整跑一次分析师"的语义，不必起整条循环。 */
    String runAnalyst(FlowContext ctx, Ledger ledger, Map<String, Object> args) {
        String role = String.valueOf(args.getOrDefault("role", "")).strip();
        var analyst = analysts.get(role);
        if (analyst == null) {
            return "未知分析师：" + role + "（可用：" + String.join(", ", availableRoles(ctx.getAs(KEY.MARKET))) + "）";
        }
        if (!supportsMarket(role, ctx.getAs(KEY.MARKET))) {
            return role + " 在当前市场不可用；可用：" + String.join(", ", availableRoles(ctx.getAs(KEY.MARKET)));
        }
        if (ledger.count >= MAX_CONSULTS) {
            return "分析预算已用尽（" + MAX_CONSULTS + "/" + MAX_CONSULTS
                + "）。请基于已得信息收敛，只输出最终 JSON。";
        }
        ledger.count++;
        long t0 = System.currentTimeMillis();
        ledger.entries.add(role);
        // 完整跑一遍：写进 ctx，最终报告里这一维就有内容（与 DAG 同一份缓存）
        analyst.analyze(ctx);
        String summary = NodeOutput.output(ctx, role);
        String answer = "【" + analyst.label() + "｜" + sentiment(ctx, role)
            + "｜置信 " + NodeOutput.confidence(ctx, role) + "】"
            + (summary == null || summary.isBlank() ? "（该维度没有产出）" : summary);
        emit(ctx, DiagnosisEvent.done("run:" + role,
            "分析·" + analyst.label(), PM_PROGRESS, sentiment(ctx, role),
            summary == null ? "" : summary));
        LOG.info("[agent run] {}（{} ms）→ {}", role, System.currentTimeMillis() - t0,
            Texts.first(answer, 80));
        return answer;
    }

    // ── 结果映射（与 PmDecider 同一套字段与护栏）────────────────

    /** 包内可见：结果映射与 DAG 的 PM 同护栏，单独测比走整条循环便宜。 */
    void commit(FlowContext ctx, JsonObject d) {
        String dec = NodeOutput.nv(d, KEY.LLM_PM_DECISION, "HOLD").toUpperCase();
        String reason = NodeOutput.nv(d, KEY.LLM_PM_REASONING, "");
        String risk = NodeOutput.nv(d, KEY.LLM_PM_RISK, "");
        String exitPlan = NodeOutput.nv(d, KEY.LLM_PM_EXIT_PLAN, "");
        String stockholdersPlan = NodeOutput.nv(d, KEY.LLM_PM_STOCKHOLDERS_PLAN, "");
        int confidence;
        int pos;
        try {
            confidence = Integer.parseInt(NodeOutput.nv(d, KEY.LLM_PM_CONFIDENCE, "50"));
            pos = Integer.parseInt(NodeOutput.nv(d, KEY.LLM_PM_POSITION, "0"));
        } catch (NumberFormatException e) {
            LOG.warn("[agent] PM 数值字段不可解析，回退 50/0：{}", e.getMessage());
            confidence = 50;
            pos = 0;
        }
        confidence = Math.max(0, Math.min(100, confidence));
        int maxPct = com.jujin.agent.assess.core.InvestStyle
            .of(ctx.<String>getOrDefault(KEY.INVEST_STYLE_ID, "value"))
            .risk().maxPositionPct();
        pos = Math.max(0, Math.min(pos, maxPct));
        if (("BUY".equals(dec) || "OVERWEIGHT".equals(dec)) && pos <= 0) {
            LOG.warn("[agent] PM {} 而仓位为 0 —— 一致性降级为 HOLD", dec);
            dec = "HOLD";
            reason = "[一致性降级：看多却零仓位，按纪律改判 HOLD] " + reason;
        }
        var calibrated = calibration.calibrate(
            ctx.getAs(KEY.ACCOUNT_ID), ctx.getAs(KEY.INVEST_STYLE_ID), dec, confidence);
        ctx.put(KEY.PM_CONFIDENCE_RAW, String.valueOf(calibrated.raw()));
        ctx.put(KEY.PM_CONFIDENCE_CALIBRATED, String.valueOf(calibrated.calibrated()));
        ctx.put(KEY.PM_CALIBRATION_APPLIED, String.valueOf(calibrated.applied()));
        ctx.put(KEY.PM_CALIBRATION_SAMPLES, String.valueOf(calibrated.samples()));
        String invalidation = NodeOutput.nv(d, KEY.LLM_PM_INVALIDATION, "[]");
        PmOutput.commit(ctx, dec, String.valueOf(confidence), reason, pos, maxPct,
            risk, exitPlan, stockholdersPlan, invalidation);
        LOG.info("[agent] PM decision for {}: {} (rawConf={}%, calibratedConf={}%, applied={}%, pos={}%)",
            ctx.getAs(KEY.CODE), dec, calibrated.raw(), calibrated.calibrated(),
            calibrated.applied(), pos);
    }

    // ── 简报与花名册 ─────────────────────────────────────────

    private List<String> availableRoles(Market market) {
        return analysts.keySet().stream()
            .filter(role -> supportsMarket(role, market))
            .toList();
    }

    private static boolean supportsMarket(String role, Market market) {
        return RoleCatalog.STANDARD.find(role)
            .map(spec -> spec.supportsMarket(market))
            .orElse(true);
    }

    private List<String> roster(Market market) {
        var lines = new ArrayList<String>();
        for (var analyst : analysts.values()) {
            var spec = RoleCatalog.STANDARD.find(analyst.role());
            if (spec.isPresent() && spec.get().supportsMarket(market)) {
                lines.add(spec.get().id() + " — " + spec.get().label());
            }
        }
        return lines;
    }

    /** 简报里的"已知事实"：只给数据，不给任何分析结论。 */
    private String snapshot(FlowContext ctx) {
        var sb = new StringBuilder();
        TechnicalSummary ts = ctx.getAs(KEY.TECHNICAL_SUMMARY);
        if (ts != null) {
            sb.append("收盘 ").append(ts.latestClose())
              .append(" | 5日 ").append(ts.chg5d()).append("%")
              .append(" | 20日 ").append(ts.chg20d()).append("%")
              .append(" | 60日高/低 ").append(ts.high60d()).append("/").append(ts.low60d())
              .append("\n均线 ").append(ts.maAlignment())
              .append(" | MACD ").append(ts.macdSignal())
              .append(" | RSI ").append(ts.rsi14()).append("(").append(ts.rsiZone()).append(")")
              .append(" | KDJ ").append(ts.kdjDirection())
              .append(" | BOLL ").append(ts.bollPosition())
              .append(" | 量比 ").append(ts.volRatio()).append("\n");
        }
        String pe = ctx.getAs(KEY.QUOTE_PE);
        String peTtm = ctx.getAs(KEY.QUOTE_PE_TTM);
        String pb = ctx.getAs(KEY.QUOTE_PB);
        if (pe != null || peTtm != null || pb != null) {
            sb.append("PE ").append(pe).append(" | PE(TTM) ").append(peTtm)
              .append(" | PB ").append(pb).append("\n");
        }
        String fin = ctx.getAs(KEY.STRUCTURED_FINANCIALS);
        if (fin != null && !fin.isBlank()) {
            sb.append(fin.length() <= 800 ? fin : fin.substring(0, 800) + "…").append("\n");
        }
        return sb.toString();
    }

    // ── 小工具 ───────────────────────────────────────────────

    /** sentiment 可能为 null（追问路径还没写过输出）—— 事件里不允许 null，统一兜底成 neutral。 */
    private static String sentiment(FlowContext ctx, String role) {
        String s = NodeOutput.sentiment(ctx, role);
        return s == null ? "neutral" : s;
    }

    private static void emit(FlowContext ctx, DiagnosisEvent e) {
        var l = ctx.<DiagnosisEvent.Listener>getAs(KEY.LISTENER);
        if (l != null) l.onEvent(e);
    }

    private static JsonObject parse(String text) {
        if (text == null || text.isBlank()) return null;
        String t = text.strip();
        int i = t.indexOf('{');
        int j = t.lastIndexOf('}');
        if (i < 0 || j <= i) return null;
        try {
            return JsonUtils.parseObject(t.substring(i, j + 1));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 本次诊断问了谁（含追问）。只为记录 —— 不参与任何判定。 */
    static final class Ledger {
        final List<String> entries = new ArrayList<>();
        int count;

        String text() {
            return entries.isEmpty() ? "（未咨询任何分析师）" : String.join("，", entries);
        }
    }
}
