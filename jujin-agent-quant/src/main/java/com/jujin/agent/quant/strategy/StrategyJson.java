package com.jujin.agent.quant.strategy;

import com.jujin.freeway.commons.json.JsonObject;

/** 策略基本面 JSON 的数值读取 — 缺失/非数字按 0，门控据此选择“不拦截”。 */
final class StrategyJson {

    private StrategyJson() {}

    static double dbl(JsonObject o, String k) {
        Object v = o == null ? null : o.get(k);
        if (v == null) return 0;
        try {
            return Double.parseDouble(v.toString());
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
