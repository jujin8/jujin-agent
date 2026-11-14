package com.jujin.agent.runtime.core;

/**
 * 正文引用的一条来源。
 *
 * <p>{@code id} 是本地证据账本分配的 {@code E1/E2…}（provider 原生引用没有编号时为空）；
 * URL/标题用于展示，citedText 是模型引用处之前的正文（provider 提供时才有）。
 * 站点/发布时间/摘要用于来源卡片；start/end 是引用在正文中的字符区间（未知为 -1）。
 */
public record AgentCitation(String id, String url, String title, String citedText,
                            String siteName, String publishedAt, String summary,
                            int startIndex, int endIndex) {

    public AgentCitation {
        if (id == null) id = "";
        if (url == null) url = "";
        if (title == null) title = "";
        if (citedText == null) citedText = "";
        if (siteName == null) siteName = "";
        if (publishedAt == null) publishedAt = "";
        if (summary == null) summary = "";
        if (startIndex < 0) startIndex = -1;
        if (startIndex < 0 || endIndex < startIndex) endIndex = -1;
    }

    /** 兼容 provider 原生引用（没有本地 E#/站点卡片/位置）。 */
    public AgentCitation(String url, String title, String citedText) {
        this("", url, title, citedText, "", "", "", -1, -1);
    }

    /** 兼容已有四参调用。 */
    public AgentCitation(String id, String url, String title, String citedText) {
        this(id, url, title, citedText, "", "", "", -1, -1);
    }

    /** 已带站点/时间/摘要、但还没有正文位置。 */
    public AgentCitation(String id, String url, String title, String citedText,
                         String siteName, String publishedAt, String summary) {
        this(id, url, title, citedText, siteName, publishedAt, summary, -1, -1);
    }
}
