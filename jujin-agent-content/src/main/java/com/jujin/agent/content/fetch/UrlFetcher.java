package com.jujin.agent.content.fetch;

import java.io.IOException;
import java.time.Duration;

/**
 * "把一个 URL 变成正文" 的通道 —— 本地抓取（{@link WebFetcher}）与 DeepSeek fetch 同形。
 *
 * <p>为什么只抽象这一层：站点配方（{@code SiteSpec}）是**拼 URL** 的事，与"谁来抓"无关；
 * 安全闸（SSRF）、正文抽取、体积/字符集处理仍由各实现自己负责 —— 把抽取也抽象掉，
 * 就变成两家都不完整的中间层。
 */
public interface UrlFetcher {

    /** 稳定标识，出现在日志与结果里（{@code local} / {@code deepseek}）。 */
    String id();

    /** 是否可用（有密钥、开关打开）。不可用时调用方应显式降级，而不是重试。 */
    boolean ready();

    WebFetcher.Result fetch(String url, Duration timeout) throws IOException, InterruptedException;
}
