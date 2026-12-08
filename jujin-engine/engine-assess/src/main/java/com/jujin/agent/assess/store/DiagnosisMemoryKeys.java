package com.jujin.agent.assess.store;

/** Stable memory keys shared by diagnosis-memory stores and prompt code. */
public final class DiagnosisMemoryKeys {

    private DiagnosisMemoryKeys() {}

    public static String key(String ticker) {
        return ticker.toUpperCase();
    }

    public static String key(String ticker, String investStyle) {
        return ticker.toUpperCase()
            + (investStyle != null && !investStyle.isBlank() ? "_" + investStyle : "");
    }
}
