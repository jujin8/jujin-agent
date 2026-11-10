package com.jujin.agent.storage.model;

/**
 * K 线周期 —— SQLite {@code bars.period} 的取值。
 *
 * <p>从 {@code KlineStore.Period} 上提到 model 包（2026-11-09，C11 端口化）：
 * 它原本嵌在**具体存储实现**里，于是任何只想"读 K 线"的模块（quant 的因子/回测）
 * 都必须 import {@code KlineStore} 这个 SQLite 类才能表达"我要周线"。
 * 周期是业务词汇，不是存储细节，放这里才对。
 */
public enum KlinePeriod {
    DAILY("D"),
    WEEKLY("W"),
    MONTHLY("M");

    /** SQLite `bars.period` 取值 —— 存储里的语义编码（不再是文件名后缀）。 */
    final String code;

    KlinePeriod(String code) { this.code = code; }

    public String code() { return code; }

    /** 从存储编码还原（未知值按日线处理，保持旧行为）。 */
    public static KlinePeriod ofCode(String code) {
        return switch (code == null ? "" : code) {
            case "W" -> WEEKLY;
            case "M" -> MONTHLY;
            default -> DAILY;
        };
    }
}
