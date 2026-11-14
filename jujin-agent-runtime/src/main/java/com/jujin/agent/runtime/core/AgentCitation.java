package com.jujin.agent.runtime.core;

/**
 * 正文引用的一条来源。当前 OpenAI 兼容路径通常没有该信息，保留它是为了让
 * provider adapter 可以在不改变 AgentLoop 的情况下补充引用。
 */
public record AgentCitation(String url, String title, String citedText) {
    public AgentCitation {
        if (url == null) url = "";
        if (title == null) title = "";
        if (citedText == null) citedText = "";
    }
}
