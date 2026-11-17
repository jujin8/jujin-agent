package com.jujin.agent.assess.core;









import com.jujin.agent.runtime.naming.NamingRules;

import java.util.List;

/**
 * Canonical analyst role registry — each analyst class owns its own role/label.
 *
 * <p>QualityGate, BullBearDebate, etc. iterate {@link #ALL} instead of
 * hardcoding role name arrays. To add an analyst, implement {@link Analyst}
 * and add its entry here.
 */
public final class AnalystRegistry {

    private AnalystRegistry() {}

    public record Entry(String role, String label) {}

    public static final List<Entry> ALL = List.of(
        e(AnalystRole.TECHNICAL,    AnalystRole.TECHNICAL_LABEL),
        e(AnalystRole.FUNDAMENTALS, AnalystRole.FUNDAMENTALS_LABEL),
        e(AnalystRole.SENTIMENT,    AnalystRole.SENTIMENT_LABEL),
        e(AnalystRole.NEWS,         AnalystRole.NEWS_LABEL),
        e(AnalystRole.POLICY,       AnalystRole.POLICY_LABEL),
        e(AnalystRole.LOCKUP,       AnalystRole.LOCKUP_LABEL),
        e(AnalystRole.HOT_MONEY,     AnalystRole.HOT_MONEY_LABEL)
    );

    static {
        for (Entry entry : ALL) validateRole(entry.role());
    }

    private static Entry e(String role, String label) {
        return new Entry(role, label);
    }

    /** 角色 ID 的注册校验 —— 新增分析师角色时走这里，不能只加字符串常量。 */
    public static void validateRole(String role) {
        NamingRules.requireRoleName(role);
        if (!role.startsWith("analyst_")) {
            throw new IllegalArgumentException(
                "分析师角色必须以 analyst_ 开头（如 analyst_technical）: " + role);
        }
    }

    /**
     * Extract analyst weight from philosophy context text.
     * Parses "分析维度权重: analyst_technical=1.3 analyst_fundamentals=0.5 ..."
     * Returns 1.0 if not found (equal weight fallback).
     */
    public static double weightFor(String role, String philCtx) {
        if (philCtx == null || philCtx.isBlank()) return 1.0;
        int start = philCtx.indexOf("分析维度权重:");
        if (start < 0) return 1.0;
        int end = philCtx.indexOf("\n", start);
        if (end < 0) end = philCtx.length();
        String line = philCtx.substring(start, end);
        // Find "role=weight" in the line
        String key = role + "=";
        int ki = line.indexOf(key);
        if (ki < 0) return 1.0;
        int vi = ki + key.length();
        int ve = vi;
        while (ve < line.length() && (Character.isDigit(line.charAt(ve)) || line.charAt(ve) == '.'))
            ve++;
        try { return Double.parseDouble(line.substring(vi, ve)); }
        catch (NumberFormatException e) { return 1.0; }
    }
}
