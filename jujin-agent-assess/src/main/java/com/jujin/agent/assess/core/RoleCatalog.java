package com.jujin.agent.assess.core;

import com.jujin.agent.runtime.naming.NamingRules;
import com.jujin.agent.storage.Market;

import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 角色目录 —— 角色身份、职责和提示词入口的唯一目录。
 *
 * <p>这里只收“角色”，不收 DAG 阶段节点（collect、quality_gate、completeness 等）。
 * 阶段标题仍以图定义 {@code title} 为真源；角色节点通过 {@code meta.role} 引用本目录。
 *
 * <p>目录本身是组合：{@link #analystRoster()} 返回一个只读契约实现，消费者不需要
 * 继承目录，也不需要知道内部 List 的存储方式。
 */
public final class RoleCatalog {

    private static final Set<Market> ALL_MARKETS = EnumSet.allOf(Market.class);
    private static final Set<Market> CN_ONLY = EnumSet.of(Market.CN);

    /** 默认目录。角色是静态定义，DI 装配直接引用这个不可变实例。 */
    public static final RoleCatalog STANDARD = new RoleCatalog(List.of(
        analystRole(AnalystRole.TECHNICAL, "技术面",
            "读取价格、量能与趋势结构，判断短线位置和关键支撑阻力。",
            "analyst-market", "You are a professional technical analyst.",
            ALL_MARKETS, 10),
        analystRole(AnalystRole.FUNDAMENTALS, "基本面",
            "评估商业模式、盈利质量、现金流与安全边际。",
            "analyst-value", "You are a fundamentals analyst.",
            ALL_MARKETS, 20),
        analystRole(AnalystRole.SENTIMENT, "情绪",
            "读取新闻与市场情绪，区分真实变化和情绪噪音。",
            "analyst-sentiment", "You are a sentiment analyst.",
            ALL_MARKETS, 30),
        analystRole(AnalystRole.NEWS, "新闻",
            "从公司公告和新闻中识别有实质影响的事件。",
            "analyst-news", "You are a news analyst.",
            ALL_MARKETS, 40),
        analystRole(AnalystRole.POLICY, "政策",
            "跟踪监管、财政和产业政策对公司的实际影响。",
            "analyst-policy", "You are an A-share policy analyst.",
            CN_ONLY, 50),
        analystRole(AnalystRole.LOCKUP, "解禁",
            "评估解禁、减持和质押带来的供给压力。",
            "analyst-lockup", "You are an A-share lockup/reduction analyst.",
            CN_ONLY, 60),
        analystRole(AnalystRole.HOT_MONEY, "游资",
            "跟踪主力资金、融资和短线资金的真实流向。",
            "analyst-hotmoney", "You are a hot-money / capital flow analyst for A-shares.",
            CN_ONLY, 70),

        role("manager", "研报综合",
            "汇总各分析师报告，提炼因果链、分歧和可证伪假设。",
            "manager", "You are an investment research manager.",
            RoleKind.MANAGER, 80),
        role("assumptions", "关键假设",
            "检查整条研究链依赖的关键假设是否被证据支持。",
            "analyst-assumptions", "You are a critical thinking coach.",
            RoleKind.REVIEWER, 85),
        role("stage_catalyst", "催化事件",
            "寻找有明确时点和可验证性的催化事件。",
            "analyst-catalyst", "You are a catalyst event analyst.",
            RoleKind.REVIEWER, 90),
        role("debate_bull", "多方",
            "从看多角度提出最强论点并接受反方压力测试。",
            "debate-bull-bear", "You are a bull-side researcher.",
            RoleKind.DEBATER, 100),
        role("debate_bear", "空方",
            "从看空角度攻击多头假设并给出证伪路径。",
            "debate-bull-bear", "You are a bear-side researcher.",
            RoleKind.DEBATER, 110),
        role("debate_neutral", "中立裁判",
            "评估多空辩论的证据质量和核心分歧，不替任何一方站台。",
            "debate-neutral", "You are a neutral debate referee.",
            RoleKind.REVIEWER, 120),
        role("observer", "观察员",
            "独立检查辩论遗漏的量价、行为和反常识信号。",
            "debate-observer", "You are Aigu (艾古), an independent market observer.",
            RoleKind.REVIEWER, 130),
        role("risk_aggressive", "激进风险",
            "从高收益/高波动角度审视仓位和止损。",
            "debate-risk-aggressive", "You are an aggressive risk-taker.",
            RoleKind.RISK, 140),
        role("risk_conservative", "保守风险",
            "从资本保全角度审视仓位、回撤和证伪风险。",
            "debate-risk-conservative", "You are a conservative risk manager.",
            RoleKind.RISK, 150),
        role("risk_neutral", "中性风险",
            "在收益与风险之间做平衡判断。",
            "debate-risk-neutral", "You are a balanced risk analyst.",
            RoleKind.RISK, 160),
        role("plan", "投资计划",
            "把研究结论转化为分阶段的投资计划。",
            "diagnosis-plan", "You are an investment strategist.",
            RoleKind.PLANNER, 170),
        role("trader", "交易方案",
            "把投资计划转化为可执行的交易方案和风控约束。",
            "diagnosis-trader", "You are an execution trader.",
            RoleKind.EXECUTOR, 180),
        role("pm", "最终决策",
            "在完整证据和风险约束下做最终组合决策。",
            "diagnosis-pm", "You are the portfolio manager.",
            RoleKind.DECIDER, 190)
    ));

    private final List<RoleSpec> all;
    private final List<RoleSpec> analysts;
    private final Map<String, RoleSpec> byId;

    public RoleCatalog(List<RoleSpec> specs) {
        if (specs == null || specs.isEmpty()) {
            throw new IllegalArgumentException("角色目录不能为空");
        }
        var sorted = specs.stream()
            .sorted(java.util.Comparator.comparingInt(RoleSpec::order))
            .toList();
        var index = new LinkedHashMap<String, RoleSpec>();
        int lastOrder = -1;
        for (RoleSpec spec : sorted) {
            var prev = index.putIfAbsent(spec.id(), spec);
            if (prev != null) throw new IllegalArgumentException("角色 ID 重复: " + spec.id());
            if (spec.order() == lastOrder) {
                throw new IllegalArgumentException("角色 order 重复: " + spec.order());
            }
            lastOrder = spec.order();
        }
        this.all = List.copyOf(sorted);
        this.analysts = this.all.stream().filter(RoleSpec::isAnalyst).toList();
        this.byId = Map.copyOf(index);
    }

    public List<RoleSpec> all() {
        return all;
    }

    public List<RoleSpec> analysts() {
        return analysts;
    }

    /** 当前市场可用的分析师；Agent PM 花名册和分析执行都从这里取。 */
    public List<RoleSpec> analystsFor(Market market) {
        return analysts.stream().filter(spec -> spec.supportsMarket(market)).toList();
    }

    /** Agent PM 可咨询的角色；非 CONSULT 角色只存在于 DAG。 */
    public List<RoleSpec> agentConsultable() {
        return all.stream().filter(RoleSpec::agentConsultable).toList();
    }

    public List<RoleSpec> visible() {
        return all.stream().filter(RoleSpec::agentVisible).toList();
    }

    public Optional<RoleSpec> find(String id) {
        return Optional.ofNullable(byId.get(id));
    }

    /** 角色英文身份的唯一读取口；提示词与 AgentView 共用。 */
    public String identity(String id) {
        return find(id)
            .orElseThrow(() -> new IllegalArgumentException("未登记的角色: " + id))
            .identity();
    }

    /** 供只需要分析师名册的消费者使用；目录不被继承。 */
    public AnalystRoster analystRoster() {
        return this::analysts;
    }

    /** 校验新分析师 ID；旧 role_* 只能读取，不能注册。 */
    public void validateAnalystRole(String id) {
        NamingRules.requireActorName(id);
        if (!id.startsWith("analyst_")) {
            throw new IllegalArgumentException(
                "分析师角色必须以 analyst_ 开头（如 analyst_technical）: " + id);
        }
        if (!byId.containsKey(id)) {
            throw new IllegalArgumentException("未登记的分析师角色: " + id);
        }
    }

    public static RoleSpec role(String id, String label, String responsibility, String promptId,
                                String identity, RoleKind kind, int order) {
        return new RoleSpec(id, label, responsibility, promptId, identity,
            ALL_MARKETS, AgentAccess.NONE, kind, order, true);
    }

    private static RoleSpec analystRole(String id, String label, String responsibility, String promptId,
                                        String identity, Set<Market> markets, int order) {
        return new RoleSpec(id, label, responsibility, promptId, identity,
            markets, AgentAccess.CONSULT, RoleKind.ANALYST, order, true);
    }
}
