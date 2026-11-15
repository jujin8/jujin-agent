package com.jujin.agent.command;

import com.jujin.agent.judgment.LedgerStats;

import java.util.Map;

/** 准确率命令共用的参数解析 — source 只接受 diagnosis/backtest。 */
final class LedgerCommandArgs {

    private LedgerCommandArgs() {}

    static String source(Map<String, Object> args) {
        Object rawArg = args == null ? null : args.get("source");
        String raw = rawArg == null ? LedgerStats.SOURCE_DIAGNOSIS : String.valueOf(rawArg);
        try {
            String normalized = LedgerStats.normalizeSource(raw);
            return normalized == null ? LedgerStats.SOURCE_DIAGNOSIS : normalized;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
