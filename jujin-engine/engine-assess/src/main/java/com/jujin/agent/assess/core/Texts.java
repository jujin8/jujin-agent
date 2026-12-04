package com.jujin.agent.assess.core;

/** 报告/诊断摘要共用的纯文本截断 — 先压平换行，再按字符数截断。 */
public final class Texts {

    private Texts() {}

    public static String first(String s, int n) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').strip();
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }
}
