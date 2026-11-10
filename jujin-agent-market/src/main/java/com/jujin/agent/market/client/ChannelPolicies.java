package com.jujin.agent.market.client;

import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * **各渠道限流规则表 —— 唯一来源**。
 *
 * <h2>为什么必须集中</h2>
 * 之前限流散在三处、互不知情：
 * <ol>
 *   <li>每个客户端类里各自 `HttpExecutor.register(...)`（6 个类，数值各写一遍）</li>
 *   <li>`EastMoneyRateLimiter`（1 秒串行间隔）—— 与上面那套并存</li>
 *   <li>`DataCollector` 的并发/节流常量（第三套）</li>
 * </ol>
 * 结果是"同一个上游被三套规则叠着限"，改一个地方另两处不知道 —— 要么过严（慢），
 * 要么过松（被封）。这里把**每个渠道一个号码**写成表，其它地方都读它。
 *
 * <h2>规则怎么定</h2>
 * 速率按"能稳定跑完又不触发风控"的经验值，且一律**宁慢勿封**：
 * 封一次要等十几分钟，慢 20% 只是多几分钟。
 *
 * <table>
 *   <tr><th>渠道</th><th>host</th><th>req/s</th><th>说明</th></tr>
 *   <tr><td>腾讯报价</td><td>qt.gtimg.cn</td><td>20</td><td>批量报价，一次可带几十只</td></tr>
 *   <tr><td>腾讯 K 线</td><td>ifzq.gtimg.cn</td><td>12</td><td>全市场补采的主通道</td></tr>
 *   <tr><td>新浪行情</td><td>sinajs.cn</td><td>20</td><td>港股/美股报价</td></tr>
 *   <tr><td>东财资金/板块</td><td>push2.eastmoney.com</td><td>3</td><td>风控较严</td></tr>
 *   <tr><td>东财数据中心</td><td>datacenter-web.eastmoney.com</td><td>2</td><td>财报/两融/一致预期</td></tr>
 *   <tr><td>东财公告</td><td>np-anotice-stock.eastmoney.com</td><td>2</td><td></td></tr>
 *   <tr><td>巨潮公告</td><td>cninfo.com.cn</td><td>2</td><td>公告全文</td></tr>
 *   <tr><td>Yahoo</td><td>query1.finance.yahoo.com</td><td>8</td><td>美股兜底</td></tr>
 * </table>
 *
 * <p>所有值可用 `-Drate.&lt;host&gt;=&lt;reqPerSec&gt;` 覆盖（host 里的点换成下划线），
 * 例如 `-Drate.web_ifzq_gtimg_cn=8`。
 */
public final class ChannelPolicies {

    private static final Logger LOG = LoggerFactory.getLogger(ChannelPolicies.class);

    /** 一条渠道规则：host 后缀 → 参数。 */
    public record Policy(String channel, String hostSuffix, double ratePerSecond,
                         Duration timeout, int maxAttempts, long backoffMs) {}

    /** 规则表（顺序即优先级：更具体的 host 先匹配）。 */
    private static final Map<String, Policy> POLICIES = new LinkedHashMap<>();

    static {
        add(new Policy("tencent-quote", "qt.gtimg.cn", 20, Duration.ofSeconds(8), 3, 300));
        // 实测：代码实际请求的是 ifzq.gtimg.cn（不带 web. 前缀）—— 规则按**真实 host** 配
        add(new Policy("tencent-kline", "ifzq.gtimg.cn", 12, Duration.ofSeconds(10), 3, 500));
        add(new Policy("tencent-fq", "gtimg.cn", 12, Duration.ofSeconds(10), 3, 500));
        add(new Policy("sina-quote", "sinajs.cn", 20, Duration.ofSeconds(8), 3, 300));
        add(new Policy("em-flow", "push2.eastmoney.com", 3, Duration.ofSeconds(10), 3, 800));
        // 实测里出现且未配规则的东财历史行情子域（K 线备用源）
        add(new Policy("em-history", "push2his.eastmoney.com", 3, Duration.ofSeconds(10), 3, 800));
        // 新浪财经常用域（新闻/财报页），比行情域更严
        add(new Policy("sina-finance", "finance.sina.com.cn", 4, Duration.ofSeconds(10), 3, 800));
        add(new Policy("em-data", "datacenter-web.eastmoney.com", 2, Duration.ofSeconds(12), 3, 1000));
        add(new Policy("em-notice", "np-anotice-stock.eastmoney.com", 2, Duration.ofSeconds(10), 3, 1000));
        add(new Policy("em-other", "eastmoney.com", 2, Duration.ofSeconds(10), 3, 800));
        add(new Policy("cninfo", "cninfo.com.cn", 2, Duration.ofSeconds(12), 3, 1000));
        add(new Policy("yahoo", "yahoo.com", 8, Duration.ofSeconds(10), 3, 500));
        // 实测：压到 4/s 仍有 41% 返回 429 —— 说明**不是速率问题，是免费额度型限流**。
        // 对额度型限流，"慢一点重试"没有意义，只会把时间耗在注定失败的请求上。
        // 所以：速率降到 2/s，**只尝试 1 次**（快速失败），让它作为备用源安静地退场。
        add(new Policy("tickflow", "tickflow.org", 2, Duration.ofSeconds(10), 1, 0));
    }

    private static void add(Policy p) {
        POLICIES.put(p.hostSuffix().toLowerCase(java.util.Locale.ROOT), p);
    }

    private ChannelPolicies() {}

    /** 全部渠道（诊断/文档用）。 */
    public static Map<String, Policy> all() {
        return Map.copyOf(POLICIES);
    }

    /**
     * 把整张表注册进 {@link HttpExecutor}（**幂等**，可反复调）。
     *
     * <p>谁都不该再自己调 `HttpExecutor.register` —— 那正是"同一个上游三套规则"的来源。
     *
     * @param symbols 配置级联（读 `rate.<host>=` 覆盖）；可为 null
     */
    public static synchronized int registerAll(SymbolSource symbols) {
        for (var p : POLICIES.values()) {
            double rate = p.ratePerSecond();
            if (symbols != null) {
                String key = "rate." + p.hostSuffix().replace('.', '_');
                String v = symbols.resolve(key, null);
                if (v != null && !v.isBlank()) {
                    try {
                        rate = Double.parseDouble(v.strip());
                    } catch (NumberFormatException e) {
                        LOG.warn("[rate] {} 覆盖值非法: {}（沿用默认 {}）", key, v, p.ratePerSecond());
                    }
                }
            }
            HttpExecutor.register(p.hostSuffix(), new HttpExecutor.SourceRules(
                p.timeout(), p.maxAttempts(), p.backoffMs(), rate,
                Set.of(429, 500, 502, 503, 504)));
        }
        LOG.info("[rate] 已注册 {} 条渠道限流规则", POLICIES.size());
        return POLICIES.size();
    }

    /** 某 host 的生效速率（未命中返回 -1，便于发现"漏配的渠道"）。 */
    public static double rateFor(String host) {
        if (host == null) return -1;
        String h = host.toLowerCase(java.util.Locale.ROOT);
        for (var p : POLICIES.values()) {
            if (h.endsWith(p.hostSuffix())) return p.ratePerSecond();
        }
        return -1;
    }
}
