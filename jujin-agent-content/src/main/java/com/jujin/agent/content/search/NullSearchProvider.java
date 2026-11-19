package com.jujin.agent.content.search;

/**
 * 未配置 provider 时的显式降级 —— **不是失败，是"这条路没开"**。
 *
 * <p>为什么要有它而不是返回 {@code null}：调用方拿到 {@code null} 会走进
 * "没有结果"的分支，于是模型把"我们没接搜索"读成"网上没这消息"。
 * 这个类存在的唯一目的就是把这句话说出来，并给出替代路径。
 */
public final class NullSearchProvider implements SearchProvider {

    private final String note;

    public NullSearchProvider() {
        this("外部搜索未配置（WEBSEARCH_PROVIDER=none）：默认 provider 是 deepseek，需要 DeepSeek 密钥"
            + "（WEBSEARCH_API_KEY；LLM 也用 DeepSeek 时可复用 LLM_API_KEY）。"
            + "当前可改用 search_news（财经新闻源）或 web_fetch（已知 URL）。");
    }

    public NullSearchProvider(String note) {
        this.note = note;
    }

    @Override public String id() { return "none"; }

    @Override public boolean ready() { return false; }

    @Override public SearchResult search(SearchQuery query) {
        return SearchResult.notConfigured(note);
    }
}
