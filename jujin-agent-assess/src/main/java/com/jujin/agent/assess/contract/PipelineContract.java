package com.jujin.agent.assess.contract;

import com.jujin.agent.assess.core.RoleCatalog;

import com.jujin.agent.assess.core.KEY;

import com.jujin.freeway.flow.FlowContext;
import com.jujin.freeway.flow.Node;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.*;

/**
 * 管线数据契约 — 文档化并校验每个 DAG 节点的 FlowContext 读写依赖。
 *
 * <h3>第一层 — 启动时静态校验</h3>
 * {@link #validate(Set)} 在引擎启动时确保每个 consumed key 有对应 producer，
 * 每个 produced key 至少有一个 downstream consumer。
 *
 * <h3>第二层 — 运行时节点校验</h3>
 * {@link #validateNode(FlowContext, String)} 在每个节点完成后调用，
 * 检查该节点声明的 produced keys 是否已写入（非 null），
 * 以及该节点声明的 consumed keys 在上游是否可用。
 *
 * <p>系统注入的 KEY（CODE, MARKET, LISTENER, MODE 等）始终可用，不在 consumed 中声明；
 * collect 写入的派生数据（NAME/BARS/STOCK 系列/DATA 系列）归 core:collect 产出，必须声明。
 * 动态节点（辩论轮次 bull_N/bear_N、风险轮次 risk_aggressive_N/risk_conservative_N/risk_neutral_N）
 * 通过 {@link #nodeContract(String)} 动态推导 key 模式。
 *
 * <p>校验模式：默认 {@link Mode#WARN}。
 */
public final class PipelineContract {

    private static final Logger LOG = LoggerFactory.getLogger(PipelineContract.class);

    private PipelineContract() {}

    /** 校验门控模式。 */
    public enum Mode { QUIET, WARN, ERROR }

    private static volatile Mode mode = Mode.WARN;

    /** 由装配层从配置注入（此前 ERROR 档是死代码：mode 无人配置）。 */
    public static void configure(Mode m) {
        mode = Objects.requireNonNull(m, "mode");
        LOG.info("PipelineContract mode = {}", m);
    }


    /** 系统注入的 KEY — 由 runGraph 写入，非 DAG 节点产出，始终可用。
     * 注意：collect 写入的派生数据（NAME/BARS/STOCK 系列/DATA 系列）不在此列 —
     * 它们归 core:collect 产出声明，缺失必须被校验发现。 */
    public static final Set<String> SYSTEM_KEYS = Set.of(
        KEY.CODE, KEY.MARKET, KEY.LISTENER,
        KEY.MODE, KEY.BACKTEST_DATE,
        KEY.INVEST_STYLE_CTX, KEY.INVEST_STYLE_ID);

    // ═══════════════════════════════════════════════════════════════
    // 第一层：静态 produced / consumed 映射
    // ═══════════════════════════════════════════════════════════════

    /**
     * 生产者：节点 @name → 写入 FlowContext 的 KEY。
     * 仅包含静态节点，动态辩论/风险节点由 {@link #nodeContract(String)} 处理。
     */
    public static Map<String, Set<String>> produced() {
        var m = new LinkedHashMap<String, Set<String>>();

        // ── 数据采集 ──（含 NodeOutput.put 的 collect 展示键）
        m.put("core:collect", Set.of(
            KEY.NAME, KEY.BARS, KEY.STOCK_IDENTITY, KEY.STOCK_INFO,
            KEY.VOLATILITY_METRICS, KEY.TECHNICAL_SUMMARY,
            KEY.WEEKLY_SUMMARY, KEY.MONTHLY_SUMMARY,
            // QUOTE_PE/PE_TTM/PB 不列入：putQuote 按数据源返回条件写入，
            // "行情源没给估值"是数据质量问题（QualityGate 的领域），非接线破损。
            KEY.AIGU_FACTOR_DATA,
            KEY.DATA_SESSION, KEY.DATA_STORE,
            KEY.summary("collect"), KEY.sentiment("collect")));

        // ── 7 位分析师 ──
        for (var a : RoleCatalog.STANDARD.analysts()) {
            // 短名 = 角色 ID 去 analyst_ 前缀（"analyst_technical" → "technical"）—
            // 修复：旧实现用 "analyst:" + role() 作 key（analyst:technical），
            // 与 consumed()/PipelineAssembly 注册的短名（analyst:technical）不一致 →
            // nodeContract 查 produced 恒 miss，分析师产出校验整体失效 + 启动 WARN 噪音；
            // 且 "fundamentals".equals(role()) 恒 false，STRUCTURED_FINANCIALS 从未入表。
            String shortName = com.jujin.agent.assess.core.AnalystRole.shortName(a.id());
            var keys = new HashSet<>(Set.of(
                KEY.summary(a.id()),
                KEY.sentiment(a.id()),
                KEY.confidence(a.id())));
            // STRUCTURED_FINANCIALS 不列入：fundamentals 按数据可得性条件写入，
            // 下游（ManagerInput/PmInput）null 安全读取 — 可选数据非接线契约。
            m.put("analyst:" + shortName, Collections.unmodifiableSet(keys));
        }

        // ── 核心节点 ──（含各节点经 NodeOutput.put 写入的 summary/sentiment，
        //  completeness 门控按 nodeId 读取；漏声明会导致每次启动"无生产者"误报）
        m.put("core:quality_gate", Set.of(
            KEY.QUALITY_SUMMARY, KEY.QUALITY_FAILURE_COUNT,
            KEY.summary("quality_gate"), KEY.sentiment("quality_gate")));
        m.put("core:manager", Set.of(
            KEY.THESIS, // THESIS_CONFLICTS 为条件字段（仅存在分歧时写入），不列入 produces
            KEY.summary("manager"), KEY.sentiment("manager")));
        m.put("core:assumptions", Set.of(
            KEY.ASSUMPTIONS, KEY.ASSUMPTION_RISKS,
            KEY.summary("assumptions"), KEY.sentiment("assumptions")));
        m.put("core:stage_catalyst", Set.of(
            KEY.CATALYST_EVENTS, KEY.CATALYST_NEAR_TERM_WATCH,
            KEY.summary("stage_catalyst"), KEY.sentiment("stage_catalyst")));
        m.put("core:plan", Set.of(
            KEY.INVESTMENT_PLAN,
            KEY.LLM_PLAN_ENTRY_RANGE, KEY.LLM_PLAN_STOP_LOSS,
            KEY.LLM_PLAN_TARGET, KEY.LLM_PLAN_HORIZON,
            KEY.LLM_PLAN_RISK_REWARD, KEY.LLM_PLAN_CATALYSTS,
            KEY.summary("plan"), KEY.sentiment("plan")));
        m.put("core:trader", Set.of(
            KEY.TRADER_PLAN,
            KEY.summary("trader"), KEY.sentiment("trader")));
        m.put("core:completeness", Set.of(
            KEY.summary("completeness"), KEY.sentiment("completeness")));
        m.put("core:neutral_debate", Set.of(
            KEY.NEUTRAL_NET_TILT, KEY.NEUTRAL_STRONGER_SIDE,
            KEY.NEUTRAL_AGREEMENT, KEY.NEUTRAL_DISAGREEMENT,
            KEY.NEUTRAL_BULL_STRONGEST, KEY.NEUTRAL_BEAR_STRONGEST,
            KEY.NEUTRAL_BLIND_SPOTS, KEY.NEUTRAL_ADVICE,
            KEY.NEUTRAL_CONFIDENCE,
            KEY.summary("neutral_debate"), KEY.sentiment("neutral_debate")));
        m.put("core:observer", Set.of(
            KEY.OBSERVER_INSIGHT, KEY.OBSERVER_INVERSION,
            KEY.OBSERVER_FLAWS, KEY.OBSERVER_PRINCIPLES,
            KEY.OBSERVER_QUALITY, KEY.OBSERVER_ADVICE,
            KEY.summary("observer"), KEY.sentiment("observer")));
        m.put("core:pm", Set.of(
            KEY.PM_DECISION, KEY.PM_CONFIDENCE,
            KEY.PM_REASONING, KEY.PM_POSITION,
            KEY.PM_RISK, KEY.PM_EXIT_PLAN, KEY.PM_STOCKHOLDERS_PLAN));

        // completeness 不产出持久性 data key（只校验）
        // 每个节点的 summary/sentiment 由 NodeOutput.put() 产出
        return Collections.unmodifiableMap(m);
    }

    /**
     * 消费者：节点 marker → 从 FlowContext 读取的 KEY。
     * 仅包含数据依赖（非系统注入 KEY）。
     * 动态辩论/风险节点由 {@link #nodeContract(String)} 处理。
     *
     * <p>注意：分析师首选 {@code DATA_SESSION/DATA_STORE} 现查（core:collect 写入），
     * {@code CAT_*} 只是无会话时的遗留回退（现无生产者）——契约只声明主路径，
     * 否则启动/运行时满屏"无生产者"误报，掩盖真问题。
     */
    public static Map<String, Set<String>> consumed() {
        var m = new LinkedHashMap<String, Set<String>>();

        // ── 数据采集（读系统注入）─ 无数据依赖

        // ── 7 位分析师 ── 首选 DATA 会话现查，各自再读 collect 的派生数据
        m.put("analyst:technical", Set.of(
            KEY.DATA_SESSION, KEY.DATA_STORE,
            KEY.BARS, KEY.TECHNICAL_SUMMARY,
            KEY.WEEKLY_SUMMARY, KEY.MONTHLY_SUMMARY,
            KEY.STOCK_IDENTITY, KEY.STOCK_INFO));
        m.put("analyst:fundamentals", Set.of(
            KEY.DATA_SESSION, KEY.DATA_STORE,
            KEY.TECHNICAL_SUMMARY,
            KEY.STOCK_IDENTITY, KEY.STOCK_INFO));
        m.put("analyst:sentiment", Set.of(
            KEY.DATA_SESSION, KEY.DATA_STORE,
            KEY.STOCK_IDENTITY, KEY.STOCK_INFO));
        m.put("analyst:news", Set.of(
            KEY.DATA_SESSION, KEY.DATA_STORE,
            KEY.STOCK_IDENTITY, KEY.STOCK_INFO));
        m.put("analyst:policy", Set.of(
            KEY.DATA_SESSION, KEY.DATA_STORE,
            KEY.STOCK_IDENTITY, KEY.STOCK_INFO));
        m.put("analyst:lockup", Set.of(
            KEY.DATA_SESSION, KEY.DATA_STORE,
            KEY.STOCK_IDENTITY, KEY.STOCK_INFO));
        m.put("analyst:hot_money", Set.of(
            KEY.DATA_SESSION, KEY.DATA_STORE,
            KEY.STOCK_IDENTITY, KEY.STOCK_INFO));

        // ── 质量闸 ── 读所有分析师的 summary
        var qgReads = new HashSet<String>();
        for (var a : RoleCatalog.STANDARD.analysts()) qgReads.add(KEY.summary(a.id()));
        m.put("core:quality_gate", Collections.unmodifiableSet(qgReads));

        // ── 研报综合 ── 读分析师产出 + 结构化财务
        // 与 ManagerInput 实读逐一对齐（旧声明含 QUOTE_*/TECHNICAL_SUMMARY 但从不读，
        // 且漏了实读的 INVEST_STYLE_CTX — validate 复活后以实读为准）。
        var mgrReads = new HashSet<String>();
        mgrReads.add(KEY.QUALITY_FAILURE_COUNT);
        mgrReads.add(KEY.INVEST_STYLE_CTX);
        for (var a : RoleCatalog.STANDARD.analysts()) {
            mgrReads.add(KEY.summary(a.id()));
            mgrReads.add(KEY.sentiment(a.id()));
        }
        m.put("core:manager", Collections.unmodifiableSet(mgrReads));

        // ── 假设评估 ──
        m.put("core:assumptions", Set.of(
            KEY.THESIS, KEY.QUALITY_SUMMARY));

        // ── 催化事件 ──
        m.put("core:stage_catalyst", Set.of(
            KEY.DATA_SESSION, KEY.DATA_STORE,
            KEY.THESIS,
            KEY.STOCK_IDENTITY, KEY.STOCK_INFO));

        // ── 中立方裁判 ── 读所有辩论产出
        // （历史轮 argument/conviction 经 buildContext 轮次循环动态读取 —
        //  轮数随配置变化，静态声明表达不了"到实际轮数为止"，由
        //  validate() 的动态键模式豁免处理，不在此枚举。）
        m.put("core:neutral_debate", Set.of(
            KEY.THESIS, KEY.QUALITY_SUMMARY));

        // ── 观察员 ── 读辩论 + 中立（投资计划/交易方案是可选上下文：
        //  observer 在 plan/trader 之前运行，声明 consumed 会导致每次 full 诊断误报）
        m.put("core:observer", Set.of(
            KEY.THESIS,
            KEY.BARS, KEY.TECHNICAL_SUMMARY,
            KEY.AIGU_FACTOR_DATA));

        // ── 投资计划 ── 读分析师 + 技术 + 估值 + thesis
        // 在 full 模式下还读 NEUTRAL_*、OBSERVER_*、CATALYST_*、辩论产出（动态 key）
        var planReads = new HashSet<>(Set.of(
            KEY.THESIS, KEY.INVEST_STYLE_CTX,
            KEY.TECHNICAL_SUMMARY,
            KEY.NEUTRAL_NET_TILT, KEY.NEUTRAL_STRONGER_SIDE,
            KEY.NEUTRAL_AGREEMENT, KEY.NEUTRAL_DISAGREEMENT,
            KEY.NEUTRAL_BULL_STRONGEST, KEY.NEUTRAL_BEAR_STRONGEST,
            KEY.NEUTRAL_BLIND_SPOTS, KEY.NEUTRAL_ADVICE,
            KEY.NEUTRAL_CONFIDENCE,
            KEY.OBSERVER_INSIGHT, KEY.OBSERVER_INVERSION,
            KEY.OBSERVER_FLAWS, KEY.OBSERVER_PRINCIPLES,
            KEY.OBSERVER_QUALITY, KEY.OBSERVER_ADVICE,
            KEY.CATALYST_EVENTS, KEY.CATALYST_NEAR_TERM_WATCH));
        m.put("core:plan", Collections.unmodifiableSet(planReads));

        // ── 交易方案 ──
        m.put("core:trader", Set.of(
            KEY.INVESTMENT_PLAN,
            KEY.LLM_PLAN_ENTRY_RANGE, KEY.LLM_PLAN_STOP_LOSS,
            KEY.LLM_PLAN_TARGET, KEY.LLM_PLAN_HORIZON));

        // ── 完整性校验 ──


        // ── 最终决策 ── 几乎读全部（含中立/观察员/催化/假设）
        var pmReads = new HashSet<>(Set.of(
            KEY.THESIS, KEY.INVEST_STYLE_ID,
            KEY.INVESTMENT_PLAN, KEY.TRADER_PLAN,
            KEY.TECHNICAL_SUMMARY,
            KEY.VOLATILITY_METRICS,
            KEY.ASSUMPTIONS, KEY.ASSUMPTION_RISKS,
            KEY.CATALYST_EVENTS, KEY.CATALYST_NEAR_TERM_WATCH,
            KEY.LLM_PLAN_HORIZON, KEY.LLM_PLAN_RISK_REWARD,
            KEY.NEUTRAL_NET_TILT, KEY.NEUTRAL_STRONGER_SIDE,
            KEY.NEUTRAL_AGREEMENT, KEY.NEUTRAL_DISAGREEMENT,
            KEY.NEUTRAL_BULL_STRONGEST, KEY.NEUTRAL_BEAR_STRONGEST,
            KEY.NEUTRAL_BLIND_SPOTS, KEY.NEUTRAL_ADVICE,
            KEY.NEUTRAL_CONFIDENCE,
            KEY.OBSERVER_INSIGHT, KEY.OBSERVER_INVERSION,
            KEY.OBSERVER_FLAWS, KEY.OBSERVER_PRINCIPLES,
            KEY.OBSERVER_QUALITY, KEY.OBSERVER_ADVICE));
        m.put("core:pm", Collections.unmodifiableSet(pmReads));

        return Collections.unmodifiableMap(m);
    }

    /** 展示键 + 辩论/风险动态族：图外序列化器按节点 id / 轮次循环消费。 */
    private static boolean isDynamicallyConsumed(String key) {
        return key.endsWith("_summary") || key.endsWith("_sentiment")
            || key.endsWith("_confidence")
            || isDynamicRoundKey(key);
    }

    /** bull_N_* / bear_N_* / risk_{agg|con|neu}_N_* / risk_{stance}_N_* — 轮数派生键。 */
    private static boolean isDynamicRoundKey(String key) {
        return key.matches("(bull|bear)_\\d+_.+")
            || key.matches("risk_(agg|con|neu)_\\d+_.+")
            || key.matches("risk_(aggressive|conservative|neutral)_\\d+_.+");
    }

    /** PM 的输入全集 = 完整性闸门的期望集（consumed("core:pm") 单源）。 */
    public static Set<String> pmInputKeys() {
        return consumed().get("core:pm");
    }

    // ═══════════════════════════════════════════════════════════════
    // 节点契约：统一入口（处理静态 + 动态节点）
    // ═══════════════════════════════════════════════════════════════

    /**
     * 获取单个节点的读写契约。
     *
     * <p>处理三种情况：
     * <ol>
     *   <li>静态节点（analyst:xxx, core:xxx）— 从 maps 查表</li>
     *   <li>辩论节点（bull_N / bear_N）— 动态推导 side+round</li>
     *   <li>风险节点（risk_aggressive_N / risk_conservative_N / risk_neutral_N）— 动态推导 stance+round</li>
     * </ol>
     *
     * @param marker 节点 marker（如 "analyst:technical", "debate:bull_0"）
     * @return (produces, consumes) 对，空集表示无声明
     */
    public static Contract nodeContract(String name) {
        // 静态节点 — 查 produced/consumed maps
        var p = produced().get(name);
        var c = consumed().get(name);
        if (p != null || c != null) {
            return new Contract(
                p != null ? p : Set.of(),
                c != null ? c : Set.of());
        }

        // 辩论节点：name 格式 "debate:bull_N" 或 "debate:bear_N"
        if (name.startsWith("debate:")) {
            var dm = name.substring(7); // "bull_0"
            int underscore = dm.indexOf('_');
            if (underscore > 0) {
                String side = dm.substring(0, underscore); // "bull" / "bear"
                int round;
                try { round = Integer.parseInt(dm.substring(underscore + 1)); }
                catch (NumberFormatException e) { return Contract.empty(); }

                // 去重：debate_summary(side,round) 与 KEY.summary(dm) 生成同一 key
                // （"bear_2_summary"）— 历史 FIXME "validate() hangs on debate:bear_2" 的根因：
                // 原 Set.of 遇重复元素抛 IllegalArgumentException，校验线程异常死亡，
                // 调用方误判为挂起。显式 add 容忍重复（同一 key 声明两次语义不变）。
                var produces = new HashSet<String>(7);
                produces.add(KEY.debate_argument(side, round));
                produces.add(KEY.debate_conviction(side, round));
                produces.add(KEY.debate_confidence(side, round));
                produces.add(KEY.debate_sentiment(side, round));
                produces.add(KEY.debate_summary(side, round));
                produces.add(KEY.summary(dm));
                produces.add(KEY.sentiment(dm));

                // 与 DebateBullBear 实读对齐：buildPreviousRoundsContext 读全部
                // 历史轮双方 argument；不读 sentiment（stance 常量随 side 恒定，
                // consensus 机制已删）也不读 STOCK_INFO/conviction。
                var consumes = new HashSet<>(Set.of(KEY.THESIS, KEY.QUALITY_SUMMARY));
                for (int pr = 0; pr < round; pr++) {
                    consumes.add(KEY.debate_argument("bull", pr));
                    consumes.add(KEY.debate_argument("bear", pr));
                }
                return new Contract(produces, Collections.unmodifiableSet(consumes));
            }
        }

        // 风险节点：name 格式 "risk:aggressive_N" / "risk:conservative_N" / "risk:neutral_N"
        // 兼容旧图的短名 agg/con/neu，只用于读取旧缓存。
        if (name.startsWith("risk:")) {
            var rm = name.substring(5); // "aggressive_0"
            int underscore = rm.indexOf('_');
            if (underscore > 0) {
                String stance = switch (rm.substring(0, underscore)) {
                    case "aggressive", "agg" -> "aggressive";
                    case "conservative", "con" -> "conservative";
                    case "neutral", "neu" -> "neutral";
                    default -> null;
                };
                if (stance == null) return Contract.empty();
                int round;
                try { round = Integer.parseInt(rm.substring(underscore + 1)); }
                catch (NumberFormatException e) { return Contract.empty(); }

                // 显式 add 去重（防御 stance 短名与全名 key 重叠 — 与 debate 节点同类问题）
                var produces = new HashSet<String>(7);
                produces.add(KEY.risk_argument(stance, round));
                produces.add(KEY.risk_position(stance, round));
                produces.add(KEY.risk_confidence(stance, round));
                produces.add(KEY.risk_sentiment(stance, round));
                produces.add(KEY.risk_summary(stance, round));
                // 展示键必须用图节点 id（"risk_aggressive_0"）——DebateRisk 经
                // NodeOutput.put(dagNode) 写、拦截器/重放按 n.id() 读；旧声明
                // 用去前缀的 rm（"agg_0"）导致每次 full 诊断 12 条假缺失告警。
                produces.add(KEY.summary("risk_" + rm));
                produces.add(KEY.sentiment("risk_" + rm));

                var consumes = new HashSet<>(Set.of(
                    KEY.VOLATILITY_METRICS,
                    KEY.INVESTMENT_PLAN, KEY.TRADER_PLAN,
                    KEY.QUALITY_SUMMARY));
                // 前一轮其他 stance 产出
                if (round > 0) {
                    for (var s : List.of("aggressive", "conservative", "neutral")) {
                        if (!s.equals(stance)) {
                            consumes.add(KEY.risk_argument(s, round - 1));
                        }
                    }
                }
                return new Contract(produces, Collections.unmodifiableSet(consumes));
            }
        }

        return Contract.empty();
    }

    /** 判断是否为结构性/路由节点（无业务逻辑）。 */
    public static boolean isStructural(Node node) {
        return switch (node.type()) {
            case START, END, EXCLUSIVE, INCLUSIVE, PARALLEL, LOOP -> true;
            default -> false;
        };
    }

    /**
     * 终端节点 — 产出被图外消费（结果组装/记忆/事件/SSE），无下游消费者。
     * "produced 无下游消费者"检查对它们恒误报，予以豁免。
     */
    private static final Set<String> TERMINAL_MARKERS = Set.of("core:pm");

    /**
     * 仅 full 模式产出的 key 全集（辩论/风险/中立/观察员/催化）。
     * light/medium 下这些 key 缺失属正常执行裁剪，非管线破损。
     */
    public static Set<String> fullOnlyKeys() {
        var s = new HashSet<String>();
        for (var m : List.of("core:neutral_debate", "core:observer", "core:stage_catalyst")) {
            s.addAll(nodeContract(m).produces());
        }
        for (int r = 0; r < 10; r++) {
            for (var side : List.of("bull", "bear")) {
                s.addAll(nodeContract("debate:" + side + "_" + r).produces());
            }
            for (var stance : List.of("aggressive", "conservative", "neutral")) {
                s.addAll(nodeContract("risk:" + stance + "_" + r).produces());
            }
        }
        return Collections.unmodifiableSet(s);
    }

    // ═══════════════════════════════════════════════════════════════
    // 第一层校验：启动时拓扑完整性
    // ═══════════════════════════════════════════════════════════════

    /**
     * 校验每个已注册 @name 的读写 KEY 是否有生产者/消费者。
     * 在 {@code PipelineAssembly.ensureReady()} 启动时调用。
     *
     * <p>校验逻辑：
     * <ol>
     *   <li>Collect all produced keys (from static maps + system keys)</li>
     *   <li>For each registered name, check every consumed key has a producer</li>
     *   <li>For each registered name, check every produced key has a consumer</li>
     * </ol>
     */
    public static void validate(Set<String> registeredNames) {
        var allProd = new HashSet<>(SYSTEM_KEYS);
        for (var name : registeredNames) {
            var c = nodeContract(name);
            allProd.addAll(c.produces());
        }

        boolean hasViolation = false;
        for (var name : registeredNames) {
            var c = nodeContract(name);

            // 检查 consumed key 是否有 producer
            for (var key : c.consumes()) {
                if (isDynamicRoundKey(key)) continue; // 轮数随配置生成，生产者必然存在到实际轮次
                if (!allProd.contains(key) && !SYSTEM_KEYS.contains(key)) {
                    LOG.warn("[PipelineContract] {} consumes '{}' — no producer found", name, key);
                    hasViolation = true;
                }
            }

            // 检查 produced key 是否有 consumer（排除仅有 system keys 的节点；
            // 终端节点 core:pm 的产出被图外消费，豁免）
            if (!c.produces().isEmpty() && !TERMINAL_MARKERS.contains(name)) {
                // 展示键（summary/sentiment/confidence）与辩论/风险动态键由图外序列化器
                // 消费：DiagnosisInterceptor(SSE)/NodeDetailCache(重放)按节点 id 动态读，
                // ResultAssembler(报告)按轮次循环读 — 静态声明看不到这些读侧，逐键豁免。
                var checkProduce = c.produces().stream()
                    .filter(k -> !isDynamicallyConsumed(k)).collect(java.util.stream.Collectors.toSet());
                boolean hasConsumer = checkProduce.isEmpty();
                for (var otherMarker : registeredNames) {
                    if (hasConsumer) break;
                    if (otherMarker.equals(name)) continue;
                    var oc = nodeContract(otherMarker);
                    for (var k : checkProduce) {
                        if (oc.consumes().contains(k)) {
                            hasConsumer = true;
                            break;
                        }
                    }
                    if (hasConsumer) break;
                }
                if (!hasConsumer) {
                    LOG.warn("[PipelineContract] {} produces {} — no downstream consumer found",
                        name, c.produces());
                    hasViolation = true;
                }
            }
        }

        if (hasViolation && mode == Mode.ERROR) {
            throw new IllegalStateException("PipelineContract validation failed — see log for details");
        }
    }

    // ═══════════════════════════════════════════════════════════════
    // 第二层校验：运行时节点级契约
    // ═══════════════════════════════════════════════════════════════

    /**
     * 运行时校验单个节点的契约遵守情况。
     *
     * <p>在 {@code DiagnosisInterceptor.onNodeEnd()} 中调用，检查：
     * <ol>
     *   <li>该节点声明的 produced keys 是否已写入 FlowContext（非 null）</li>
     *   <li>该节点声明的 consumed keys 是否在上游可用</li>
     * </ol>
     *
     * @param ctx    FlowContext
     * @param marker 节点 marker（如 "analyst:technical", "debate:bull_0"）
     */
    public static void validateNode(FlowContext ctx, String marker) {
        Mode currentMode = mode;
        if (currentMode == Mode.QUIET) return;

        var contract = nodeContract(marker);
        // 模式感知：非 full 模式下 full-only key 缺失是执行裁剪而非破损，跳过；
        // 回测模式下 QUOTE_* 本来就没有（DataAssembler 按设计跳过报价抓取），同样跳过。
        boolean fullMode = "full".equals(ctx.<String>getAs(KEY.MODE));
        boolean backtest = ctx.getAs(KEY.BACKTEST_DATE) != null;
        Set<String> fullOnly = fullMode ? Set.of() : fullOnlyKeys();

        // 检查 produced keys — 节点完成后应已写入
        for (var key : contract.produces()) {
            if (ctx.get(key) == null) {
                String msg = "[PipelineContract] {} completed but produced key '{}' is null/missing";
                switch (currentMode) {
                    case ERROR -> throw new IllegalStateException(
                        "Node " + marker + " did not produce required key: " + key);
                    case WARN -> LOG.warn(msg, marker, key);
                }
            } else if (LOG.isDebugEnabled()) {
                LOG.debug("[PipelineContract] {} produced '{}' OK", marker, key);
            }
        }

        // 检查 consumed keys — 上游数据应可用
        for (var key : contract.consumes()) {
            if (SYSTEM_KEYS.contains(key)) continue; // 系统注入始终可用
            if (!fullMode && fullOnly.contains(key)) continue; // 非 full 裁剪，非破损
            if (backtest && (KEY.QUOTE_PE.equals(key)
                    || KEY.QUOTE_PE_TTM.equals(key) || KEY.QUOTE_PB.equals(key))) continue; // 回测无报价
            if (ctx.get(key) == null) {
                String msg = "[PipelineContract] {} consumes '{}' but upstream data is missing";
                switch (currentMode) {
                    case ERROR -> throw new IllegalStateException(
                        "Node " + marker + " requires missing key: " + key);
                    case WARN -> LOG.warn(msg, marker, key);
                }
            }
        }
    }

    /**
     * 节点契约数据：produced keys + consumed keys。
     */
    public record Contract(Set<String> produces, Set<String> consumes) {
        static Contract empty() { return new Contract(Set.of(), Set.of()); }
    }
}
