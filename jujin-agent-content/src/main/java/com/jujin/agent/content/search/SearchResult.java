package com.jujin.agent.content.search;

import java.util.List;

/**
 * 一次外部检索的结果 —— **失败要能说清是哪种失败**。
 *
 * <p>沿用本项目对"假阴性"的一贯态度：没配 provider、provider 报错、真没结果，
 * 是三件事，回给模型的措辞必须不同。静默返回空列表会让模型得出"网上没有这消息"，
 * 那是最危险的一种错误。
 *
 * @param hits     命中的条目（{@code failed} 为真时通常为空）
 * @param failed   这次检索是否失败（网络/鉴权/配额/解析）
 * @param provider provider 标识（{@code none} 表示未配置）
 * @param note     人话说明：失败原因或降级指引；成功时为 null
 */
public record SearchResult(List<SearchHit> hits, boolean failed, String provider, String note) {

    public SearchResult {
        hits = hits == null ? List.of() : List.copyOf(hits);
    }

    public static SearchResult ok(String provider, List<SearchHit> hits) {
        return new SearchResult(hits, false, provider, null);
    }

    /** 未配置 provider —— 不是失败，是"这条路没开"，调用方应据此改用别的工具。 */
    public static SearchResult notConfigured(String note) {
        return new SearchResult(List.of(), true, "none", note);
    }

    public static SearchResult failed(String provider, String note) {
        return new SearchResult(List.of(), true, provider, note);
    }

    public boolean isEmpty() {
        return hits.isEmpty();
    }
}
