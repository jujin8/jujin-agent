package com.jujin.agent.content.search;

/**
 * 外部搜索 provider —— 一个实现就是一个可用的搜索服务。
 *
 * <p>为什么要有这一层：搜索服务是**会换的**（密钥、配额、区域可用性、结果质量），
 * 而工具契约（`web_search` 的入参与措辞）不该跟着换。参照 cindy 的 web search 插件
 * 与 solon 的 websearch：都是"一个统一请求/响应模型 + 多个 provider 实现"。
 *
 * <p>provider 自己负责把各自的 JSON 方言翻译成 {@link SearchHit}；
 * **解析失败必须返回 {@code failed}，不许返回空列表**（见 {@link SearchResult}）。
 */
public interface SearchProvider {

    /** 稳定标识，出现在结果与日志里（{@code tavily} / {@code brave} / {@code none}）。 */
    String id();

    /** 是否可用（有密钥、开关打开）。不可用时调用方应显式降级而不是重试。 */
    boolean ready();

    SearchResult search(SearchQuery query);
}
