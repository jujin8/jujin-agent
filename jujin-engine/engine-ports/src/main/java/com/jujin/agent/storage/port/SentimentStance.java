package com.jujin.agent.storage.port;

import java.util.Locale;

/** 情绪/观点词 → 三档方向 — 账本判责的唯一归一化实现。 */
public final class SentimentStance {

    private SentimentStance() {}

    public static String normalize(String sentiment) {
        if (sentiment == null) return "NEUTRAL";
        String s = sentiment.toLowerCase(Locale.ROOT);
        if (s.contains("bull") || s.contains("看多") || s.contains("positive")) return "BULLISH";
        if (s.contains("bear") || s.contains("看空") || s.contains("negative")) return "BEARISH";
        return "NEUTRAL";
    }
}
