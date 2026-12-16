package com.jujin.agent.effects;

import java.util.Map;
import java.util.Set;
import com.jujin.agent.runtime.core.Sensitivity;
import com.jujin.agent.runtime.core.ToolSpec;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolGate;

/**
 * 审批策略 —— 决定一个工具调用是**直接放行**、**先问用户**、还是**拒绝**。
 *
 * <p>语义骨架借自 soloncode 的三元组：**`DENY > ALLOW > ASK`**（拒绝优先于放行，
 * 放行优先于询问）—— 顺序很重要：若"询问"优先于"放行"，用户会被一堆本可自动完成的
 * 只读操作打断。
 *
 * <p><b>默认策略是"全放行"</b>，因为 jujin 是**本地单用户**应用：用户就是所有者，
 * 每一步都弹确认只会把 agent 变成"逐条点按钮"。策略的价值在于**可切换**：
 * 一旦接入定时任务、脚本、或多人共享同一份数据，就必须收紧。
 *
 * <p><b>为什么按 sensitivity 而不是按工具名</b>：按名字列白名单，每加一个工具就要改策略表
 * （漏改就是漏洞）。按副作用等级判，新工具只要声明正确就自动获得合适的策略。
 */
public class ApprovalPolicy implements com.jujin.agent.runtime.tool.ToolGate {

    /** 全放行（本地单用户默认）。 */
    private static final ApprovalPolicy PERMISSIVE = new ApprovalPolicy(
        Set.of(), Set.of(), Set.of(Sensitivity.READ, Sensitivity.NETWORK, Sensitivity.WRITE));

    private final Set<Sensitivity> denied;
    private final Set<Sensitivity> ask;
    private Set<String> allowedByName;
    /** 逐工具强制询问（名字级覆盖，优先于等级级判定）。 */
    private Set<String> confirmByName = Set.of();
    /** 逐工具硬拒绝（用于"只读复核"等场景，连询问都不给）。 */
    private Set<String> denyByName = Set.of();
    /** 无人值守场景下允许的写工具白名单。 */
    private Set<String> allowedWriteTools = Set.of();

    private ApprovalPolicy(Set<Sensitivity> denied, Set<Sensitivity> ask, Set<Sensitivity> allowed) {
        this.denied = denied;
        this.ask = ask;
        this.allowedByName = allowed.stream().map(Enum::name).collect(java.util.stream.Collectors.toSet());
    }

    public static ApprovalPolicy permissive() {
        return PERMISSIVE;
    }

    /** 读放行、写/外发要问（最常用的"安全默认"）。 */
    public static ApprovalPolicy confirmWrites() {
        return new ApprovalPolicy(Set.of(), Set.of(Sensitivity.WRITE, Sensitivity.NETWORK),
            Set.of(Sensitivity.READ));
    }

    /** 只允许只读（定时任务/无人值守场景）。 */
    public static ApprovalPolicy readOnly() {
        return new ApprovalPolicy(Set.of(Sensitivity.WRITE, Sensitivity.NETWORK), Set.of(),
            Set.of(Sensitivity.READ));
    }

    /**
     * **无人值守策略** —— 读与外发放行，写入默认拒绝，仅白名单例外。
     *
     * <p>为什么不是直接 {@link #readOnly()}：定时任务的产物本身要落库
     * （{@code save_report}），完全只读会让"到点跑一轮分析并存下来"做不成。
     * 为什么不是 {@link #confirmWrites()}：无人值守时没有人能回答 ASK，
     * 一次 ASK 会把这一轮挂成 {@code AWAITING_USER} 然后永远等下去 ——
     * 拒绝（DENY）至少会让模型收到"策略拒绝，请换只读方式"并继续。
     *
     * <p><b>网络放行的理由</b>：{@code web_search}/{@code web_fetch} 是取数手段，
     * 与采集行情同类，且已有 {@code SsrfGuard} 兜住内网地址；定时跑"每天的新闻面"
     * 必须能联网。真正的放大风险在**写入**（改自选、改画像、再建一条定时任务），
     * 那些一律默认拒绝。
     *
     * @param allowedWriteTools 允许执行的写工具名（如 {@code save_report}）。
     *                          <b>不要</b>把 {@code schedule_create}/{@code schedule_cancel}
     *                          放进来 —— 那是"定时任务自建定时任务"的自我放大回路。
     */
    public static ApprovalPolicy unattended(Set<String> allowedWriteTools) {
        var p = new ApprovalPolicy(Set.of(Sensitivity.WRITE), Set.of(),
            Set.of(Sensitivity.READ, Sensitivity.NETWORK));
        p.allowedWriteTools = allowedWriteTools == null ? Set.of() : Set.copyOf(allowedWriteTools);
        return p;
    }

    /**
     * 按名字额外要求确认（个别工具的临时收紧）。
     *
     * <p>为什么不是"改 sensitivity"：工具的副作用等级是**事实**（它确实写盘），
     * 不该为了运营需要去改声明。策略只是"此刻要不要问"，与事实分开。
     */
    public ApprovalPolicy requireConfirmFor(String toolName) {
        var next = new java.util.LinkedHashSet<>(confirmByName);
        next.add(toolName);
        var p = new ApprovalPolicy(denied, ask, Set.of());
        p.allowedByName = allowedByName;
        p.confirmByName = Set.copyOf(next);
        p.denyByName = denyByName;
        p.allowedWriteTools = allowedWriteTools;
        return p;
    }

    /**
     * 按工具名**硬拒绝**（DENY，不是 ASK）。
     *
     * <p>用于无人值守的只读复核：{@code ask_user} 虽然是 READ，但它会登记一个
     * 等待用户的问题，和"只读、不打扰"的语义冲突。按名字拒绝比把它标成 WRITE 更准确 ——
     * 副作用等级是事实，策略只是此刻要不要允许。
     */
    public ApprovalPolicy denyTool(String toolName) {
        if (toolName == null || toolName.isBlank()) return this;
        var next = new java.util.LinkedHashSet<>(denyByName);
        next.add(toolName);
        var p = new ApprovalPolicy(denied, ask, Set.of());
        p.allowedByName = allowedByName;
        p.confirmByName = confirmByName;
        p.denyByName = Set.copyOf(next);
        p.allowedWriteTools = allowedWriteTools;
        return p;
    }

    /**
     * 叠加"会话级已授权工具"：已授权 → ALLOW，其余按 base 判。
     *
     * <p>语义：{@code grantCheck} 为真的工具**直接放行**（用户本会话已同意过）。
     * 用函数而不是集合，是为了让 runtime 不依赖 harness 的 {@code ApprovalGrants}
     * （依赖方向：harness → runtime，不许反过来）。
     *
     * @param base       未授权时的策略
     * @param grantCheck 判定"该工具在本会话是否已被同意"
     */
    public static ApprovalPolicy withGrants(ApprovalPolicy base,
                                            java.util.function.Predicate<String> grantCheck) {
        var b = base == null ? PERMISSIVE : base;
        return new ApprovalPolicy(Set.of(), Set.of(), Set.of()) {
            @Override public Decision decide(ToolSpec spec) {
                if (spec == null) return ToolGate.Decision.DENY;
                var baseDecision = b.decide(spec);
                // 会话授权只放宽 ASK → ALLOW，不能绕过 DENY（只读复核/硬拒绝/敏感级别拒绝）。
                if (baseDecision == ToolGate.Decision.ASK
                        && grantCheck != null && grantCheck.test(spec.name())) {
                    return ToolGate.Decision.ALLOW;
                }
                return baseDecision;
            }
        };
    }

    /**
     * 判定。
     *
     * <p>顺序即优先级：**DENY > ALLOW > ASK**。
     */
    public Decision decide(ToolSpec spec) {
        if (spec == null) return ToolGate.Decision.DENY;
        if (denyByName.contains(spec.name())) return ToolGate.Decision.DENY;
        if (confirmByName.contains(spec.name())) return ToolGate.Decision.ASK;
        if (allowedWriteTools.contains(spec.name())) return ToolGate.Decision.ALLOW;
        var level = spec.sensitivity();
        if (denied.contains(level)) return ToolGate.Decision.DENY;
        if (allowedByName.contains(level.name())) return ToolGate.Decision.ALLOW;
        if (ask.contains(level)) return ToolGate.Decision.ASK;
        return ToolGate.Decision.ALLOW;
    }

    public Decision decide(Tool ability) {
        return decide(ability == null ? null : ability.spec());
    }

    /** 人读的摘要（写进日志/运维页）。 */
    public Map<String, Object> describe() {
        var m = new java.util.LinkedHashMap<String, Object>();
        m.put("deny", denied.stream().map(Enum::name).sorted().toList());
        m.put("ask", ask.stream().map(Enum::name).sorted().toList());
        m.put("allow", allowedByName.stream().sorted().toList());
        return m;
    }
}
