package com.jujin.agent.abilities.events;

/** 事件标题/正文的最小清洗，避免 HTML 标签和换行污染工具输出。 */
final class EventText {

    private EventText() {}

    static String clean(String s) {
        return s == null ? "" : s.replaceAll("<[^>]+>", "").strip();
    }

    static String shorten(String s) {
        String one = clean(s).replace('\n', ' ').replaceAll("\\s+", " ").strip();
        return one.length() <= 160 ? one : one.substring(0, 157) + "…";
    }
}
