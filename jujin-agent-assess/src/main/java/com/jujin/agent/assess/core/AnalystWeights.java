package com.jujin.agent.assess.core;

/** 从投资风格上下文解析某个分析师维度的权重。组合在消费端使用，不放进角色目录。 */
public final class AnalystWeights {

    private AnalystWeights() { }

    /**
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
        String key = AnalystRole.canonical(role) + "=";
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
