package com.jujin.agent.runtime.core;

/**
 * 正文引用的一条来源。
 *
 * <p>{@code id} 是本地证据账本分配的 {@code E1/E2…}（provider 原生引用没有编号时为空）；
 * URL/标题用于展示，citedText 是模型引用处之前的正文（provider 提供时才有）。
 */
public record AgentCitation(String id, String url, String title, String citedText) {

    public AgentCitation {
        if (id == null) id = "";
        if (url == null) url = "";
        if (title == null) title = "";
        if (citedText == null) citedText = "";
    }

    /** 兼容 provider 原生引用（没有本地 E#）。 */
    public AgentCitation(String url, String title, String citedText) {
        this("", url, title, citedText);
    }
}
