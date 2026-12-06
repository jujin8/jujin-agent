package com.jujin.agent.market.spi;

import com.jujin.agent.storage.Market;
import com.jujin.agent.storage.model.DataItem;
import com.jujin.agent.storage.model.DataTopic;

import java.time.LocalDate;
import java.util.List;
import java.util.Set;

/**
 * Adapter wrapping a single external data source.
 * Each adapter owns its HttpClient, parses its response, and returns DataItems.
 */
public interface SourceAdapter {

    /** Unique logical name, e.g. "tencent-quote", "sina-kline". */
    String name();

    /** Topics this adapter can handle. */
    Set<DataTopic> topics();

    /** Markets this adapter supports. */
    Set<Market> markets();

    /**
     * Fetch data items. Return empty list on "no data", throw on "source down"
     * to trigger fallback chain in MarketDataFeed.
     */
    List<DataItem> fetch(DataTopic topic, String code, Market market) throws Exception;

    /**
     * Fetch data items as-of a specific date (for backtest replay).
     *
     * <p><b>默认拒绝历史重放</b>：外部数据源只会给"现在"的数据，忽略日期直接返回
     * 就把未来数据灌进了历史（前视偏差，回测指标随之虚高且无法察觉）。
     * 因此默认实现返回空；只有真正知道"怎么按日期取材"的适配器才覆写本方法。
     *
     * <p>这与本项目其它默认值的原则一致：**默认 fail-closed**，
     * 新增适配器忘了实现只会少一份数据（能看出来），不会静默引入未来数据（看不出来）。
     */
    default List<DataItem> fetch(DataTopic topic, String code, Market market, LocalDate asOfDate) throws Exception {
        if (asOfDate != null) return List.of();
        return fetch(topic, code, market);
    }

    /** Enable/disable this adapter at runtime. */
    default boolean isEnabled() { return true; }
    default void setEnabled(boolean enabled) {}

    /**
     * 数据源台账条目 —— 静态身份/能力声明。
     *
     * <p><b>默认 fail-safe</b>：按"实时源、不支持 asOf、无需认证"声明，
     * 宁可少写能力，也不虚构没有验证过的 asOf/缓存语义；有特殊语义的适配器覆写。
     * 这是纯声明，不允许在这里发网络请求或读运行时状态。
     */
    default SourceDescriptor descriptor() {
        return SourceDescriptor.live(name());
    }
}
