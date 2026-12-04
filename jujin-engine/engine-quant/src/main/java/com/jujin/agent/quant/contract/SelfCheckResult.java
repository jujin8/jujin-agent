package com.jujin.agent.quant.contract;

import java.util.List;

/**
 * 策略自检结果。
 *
 * <p>分级语义（与基座处置策略对应）：
 * <ul>
 *   <li>{@code ok=true, errors 空} — 策略可用</li>
 *   <li>{@code ok=true, warnings 非空} — 可用但数据有缺口（回测时走补算/降级路径）</li>
 *   <li>{@code ok=false} — 静态错误（权重空/因子集非法等），基座禁用该策略</li>
 * </ul>
 *
 * @param ok       是否可用
 * @param warnings 数据级警告（不阻断）
 * @param errors   静态错误（阻断，禁用策略）
 */
public record SelfCheckResult(boolean ok, List<String> warnings, List<String> errors) {

    public static SelfCheckResult pass() {
        return new SelfCheckResult(true, List.of(), List.of());
    }

    public static SelfCheckResult passWithWarnings(String... warnings) {
        return new SelfCheckResult(true, List.of(warnings), List.of());
    }

    public static SelfCheckResult failed(String... errors) {
        return new SelfCheckResult(false, List.of(), List.of(errors));
    }
}
