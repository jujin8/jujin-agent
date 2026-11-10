package com.jujin.agent.storage;

/**
 * **读失败**（不是"没有数据"）。
 *
 * <p>为什么必须区分：存储层过去把所有读异常 `catch` 成空集合。空集在下游的含义是
 * "这只票没有复权因子 / 这天没有因子行"，于是
 * <ul>
 *   <li>复权因子读失败 → {@code factorAt} 兜底 1.0 → <b>静默按未复权价计算</b></li>
 *   <li>因子表读失败 → 回测当成"该日无因子"，触发实时补算或直接少算</li>
 * </ul>
 * 两类都会产出"看起来正常"的错误结果，且没有任何告警。
 *
 * <p>现在：真异常抛本异常（携带被读对象），"确实没有记录"仍返回空集合。
 * 调用方必须显式决定——要么失败，要么记录一次可见的降级。
 */
public final class DataReadException extends RuntimeException {

    private final String target;

    public DataReadException(String target, String message, Throwable cause) {
        super(message + "（读取目标: " + target + "）", cause);
        this.target = target;
    }

    /** 被读对象，如 {@code adj_factor:600519}、{@code precomputed_factors:2026-11-06}。 */
    public String target() {
        return target;
    }
}
