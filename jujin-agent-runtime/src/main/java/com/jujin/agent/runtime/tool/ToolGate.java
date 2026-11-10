package com.jujin.agent.runtime.tool;

import com.jujin.agent.runtime.core.ToolSpec;

/**
 * 工具调用的**放行判定** —— 内核只认这一个问题："这次调用批不批？"
 *
 * <h2>为什么是端口，而不是直接持有 {@code ApprovalPolicy}</h2>
 * 循环必须能调用工具，所以"批不批"是它的词汇；但**谁来决定**不该写进内核。
 * 早先 `AgentLoop` 直接持有具体策略类，于是"内核"认识"按敏感度分级 + 名字白名单"这套规则，
 * 而这些规则会随产品变（无人值守、审批卡片、按账户的授权……）——每变一次都要动内核。
 *
 * <p>反过来把策略放进来更糟：`effects` 要用 {@code ToolSpec}/{@code Sensitivity}，
 * 若 `runtime` 又依赖 `effects`，**模块级就成环**（2026-11-11 试过，Maven 直接拒建）。
 * 正确方向是**内核定义端口、效果层提供实现**。
 *
 * <p>三条实现约定（`effects` 那边实现时必须守住）：
 * <ol>
 *   <li>{@code spec == null} → {@link Decision#DENY}（宁可拒一个空对象，也不放行未知调用）；</li>
 *   <li>判定必须是**纯函数**：同一 spec 多次问必须同一答案，不许有"问过一次就算批了"的隐藏状态；</li>
 *   <li>真正的"记住这次批准"属于审批流（{@code ApprovalGrants}），不在这里。</li>
 * </ol>
 */
public interface ToolGate {

    /** 判定结果。**三值**，因为"问用户"和"拒绝"是两件事：前者可能被同意，后者不会。 */
    enum Decision {
        /** 直接执行。 */
        ALLOW,
        /** 需要用户明确同意后才执行。 */
        ASK,
        /** 直接拒绝（连问都不问）。 */
        DENY
    }

    /** 这次调用批不批。 */
    Decision decide(ToolSpec spec);

    /** 便捷重载：直接对工具对象判定（取它的 {@code spec()}，null 同样按拒绝处理）。 */
    default Decision decide(Tool tool) {
        return decide(tool == null ? null : tool.spec());
    }

    /** 全放行（本地单用户默认；测试与离线装配也用它）。 */
    static ToolGate permissive() {
        return spec -> spec == null ? Decision.DENY : Decision.ALLOW;
    }
}
