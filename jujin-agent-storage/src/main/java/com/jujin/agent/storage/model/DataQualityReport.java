package com.jujin.agent.storage.model;

import java.util.Map;

/**
 * L0 数据不变量校验结果（契约面值类型）。
 *
 * <p>为什么不在 abilities 直接使用 {@code DataL0Check.Report}：那是 `storage.db`
 * 表级实现里的嵌套类型，上层直连它会让能力层永久绑定 SQLite 实现（端口化债务守卫会拦）。
 *
 * @param totalBars  行情表总行数（读不到为 0）
 * @param violations 规则名 → 违规行数（0 = 通过）
 */
public record DataQualityReport(long totalBars, Map<String, Long> violations) {

    public boolean ok() {
        return violations.values().stream().allMatch(v -> v == 0);
    }

    public long total() {
        return violations.values().stream().mapToLong(Long::longValue).sum();
    }

    /** 单行人读摘要（工具/日志共用同一口径）。 */
    public String summary() {
        if (ok()) return "L0 ✅ 全部通过（bars " + totalBars + " 行）";
        var bad = new java.util.ArrayList<String>();
        violations.forEach((k, v) -> {
            if (v != null && v > 0) bad.add(k + "=" + v);
        });
        return "L0 ❌ " + bad.size() + " 项违规（bars " + totalBars + " 行）："
            + String.join("，", bad);
    }
}
