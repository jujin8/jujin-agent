package com.jujin.agent.content.fetch;

import com.jujin.agent.content.search.SiteSpec;
import com.jujin.freeway.ioc.annotation.Inject;
import com.jujin.freeway.ioc.annotation.Symbol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;

/**
 * 抓取通道的选择器 —— {@code WEBFETCH_PROVIDER=deepseek|local}（默认 deepseek）。
 *
 * <p>为什么要有它：站点的**配方**（{@link SiteSpec}）与"谁来抓"是两件事。配方只负责拼 URL，
 * 抓取可以是 DeepSeek 的 fetch（免费、正文质量通常更好）或本地抽取（离线可控）。
 * 把它放在一个通道里，上层（工具/节点）只认 {@code fetch(url)}。
 *
 * <p>配置了 {@code deepseek} 却没有 key 时：**回退到本地并 WARN**。理由与"未配置的搜索"
 * 不同 —— 抓取本来就有可用的本地实现，回退不会造成假阴性（不会把"抓不到"说成"不存在"），
 * 只是质量下降；而静默失败会让每次抓取都白跑一次。
 */
public final class FetchChannel {

    private static final Logger LOG = LoggerFactory.getLogger(FetchChannel.class);

    private final UrlFetcher active;

    @Inject
    public FetchChannel(WebFetcher local, DeepSeekFetchProvider deepseek,
                        @Symbol("${WEBFETCH_PROVIDER:deepseek}") String provider) {
        String p = provider == null ? "" : provider.trim().toLowerCase(java.util.Locale.ROOT);
        if (p.equals("deepseek")) {
            if (deepseek.ready()) {
                this.active = deepseek;
            } else {
                LOG.warn("[webfetch] WEBFETCH_PROVIDER=deepseek 但没有可用密钥"
                    + "（WEBFETCH_API_KEY，或 LLM 也是 DeepSeek 时的 LLM_API_KEY）—— 回退到本地抓取");
                this.active = local;
            }
        } else if (!p.isEmpty() && !p.equals("local") && !p.equals("none")) {
            LOG.warn("[webfetch] 未知的 WEBFETCH_PROVIDER={}（可用 local|deepseek）—— 用本地抓取", provider);
            this.active = local;
        } else {
            this.active = local;
        }
        LOG.info("[webfetch] channel={}", active.id());
    }

    /** 测试/无配置场景：只用本地通道。 */
    public static FetchChannel localOnly(WebFetcher local) {
        return new FetchChannel(local, new DeepSeekFetchProvider("", "", Duration.ofSeconds(1)),
            "local");
    }

    public String id() { return active.id(); }

    public boolean ready() { return active.ready(); }

    public WebFetcher.Result fetch(String url, Duration timeout)
            throws IOException, InterruptedException {
        return active.fetch(url, timeout);
    }

    /** 配方 → URL → 同一个通道。配方只在本地实现里有（{@link SiteSpec#resolve(Map)}）。 */
    public WebFetcher.Result fetchSite(SiteSpec site, Map<String, String> params, Duration timeout)
            throws IOException, InterruptedException {
        return fetch(site.resolve(params), timeout);
    }
}
