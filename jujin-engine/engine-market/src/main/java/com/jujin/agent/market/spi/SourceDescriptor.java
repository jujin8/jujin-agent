package com.jujin.agent.market.spi;

import com.jujin.agent.storage.Market;

import java.util.Set;

/**
 * 数据源的**静态**身份与能力描述 —— 台账的一半（另一半是 MarketDataFeed 里的运行时健康度）。
 *
 * <p>为什么放在代码里而不是 Markdown：这个台账要回答"有哪些源、各自覆盖什么、
 * 需要什么凭证"，而这三件事会随代码演进。写在文档里必然会和适配器实现漂移，
 * 模型照着过时文档去判断缺数据原因，比没有台账更糟。
 *
 * <p>字段都是**声明**，不是探测结果：{@link #asOf()} 说明历史（asOf）数据从哪来——
 * 适配器自己回放、还是本地存储/Resolver 读取，或者根本不支持。
 * 真正的健康度看 {@code MarketDataFeed.sources()}。
 *
 * @param provider       数据提供方标识；默认用适配器 {@link SourceAdapter#name()}
 * @param mode           取数方式：外部实时 / 本地缓存 / 本地派生
 * @param asOf           历史（asOf）取材方式
 * @param costTier       成本档位：免费 / 免费额度 / 付费（路由排序用，默认 FREE）
 * @param writeBackMarkets 该源会真正写入 KlineStore 的市场；空集 = 不写库（刷新不能只看返回内容）
 * @param priceAdjustment 价格口径（RAW/QFQ/HFQ）；本版写库只接受 RAW
 * @param volumeUnit      成交量单位（SHARES/LOTS）；未声明 = 不允许写库
 * @param amountUnit      成交额单位（YUAN/WAN）；未声明 = 不允许写库
 * @param currency        币种（CN 用 CNY）；写库时必须声明
 * @param authEnv        需要的认证环境变量名（只放名字，绝不放值）；无需认证为 null
 * @param notes          一句话说明（可为空字符串），例如持久化能力、兜底关系
 */
public record SourceDescriptor(
    String provider,
    Mode mode,
    AsOfMode asOf,
    CostTier costTier,
    Set<Market> writeBackMarkets,
    PriceAdjustment priceAdjustment,
    VolumeUnit volumeUnit,
    AmountUnit amountUnit,
    String currency,
    String authEnv,
    String notes) {

    /** 取数方式 —— 决定"缺数据"时该检查网络、本地库还是上游推导链。 */
    public enum Mode {
        /** 直接请求外部上游（实时数据）。 */
        LIVE,
        /** 读本地持久化缓存，不请求外部。 */
        LOCAL_CACHE,
        /** 由本地其它数据推导（如用 K 线价量推导资金流）。 */
        DERIVED
    }

    /**
     * 历史（asOf）数据从哪来 —— **必须区分**，否则会把"数据能回放"误读成
     * "adapter.fetch(asOfDate) 现在就能返回历史"。
     */
    public enum AsOfMode {
        /** 不支持历史回放。 */
        NONE,
        /** 适配器自己支持：fetch(asOfDate) 能按日期返回历史数据。 */
        ADAPTER,
        /** 数据可用于历史回放，但由本地存储/Resolver 按 asOf 读取；
         *  适配器本身的 fetch(asOfDate) 仍 fail-closed 返回空（防未来数据泄漏）。 */
        STORAGE
    }

    /** 价格口径 —— 本版写库只接受 {@link #RAW}（存不复权真实价，读取时再前复权）。 */
    public enum PriceAdjustment { RAW, QFQ, HFQ }

    /** 成交量单位 —— 标准是「手」；上游给「股」时由归一化层 ÷100。 */
    public enum VolumeUnit { SHARES, LOTS }

    /** 成交额单位 —— 标准是「万元」；上游给「元」时由归一化层 ÷10000。 */
    public enum AmountUnit { YUAN, WAN }

    /**
     * 成本档位 —— 只用于路由排序（COST / LOCAL_FIRST），不代表实际计费规则。
     * 顺序即优先级：{@code FREE < FREE_TIER < PAID}。
     */
    public enum CostTier {
        /** 完全免费（公开接口/本地数据）。 */
        FREE,
        /** 免费额度，超额可能受限。 */
        FREE_TIER,
        /** 付费/需要付费账户。 */
        PAID
    }

    /** 兼容旧调用（5 参数）：成本默认 {@link CostTier#FREE}，不声明写库市场与数据语义。 */
    public SourceDescriptor(String provider, Mode mode, AsOfMode asOf,
                            String authEnv, String notes) {
        this(provider, mode, asOf, CostTier.FREE, Set.of(), null, null, null, null, authEnv, notes);
    }

    /** 兼容旧调用（6 参数）：不声明写库市场与数据语义（因此不允许写库）。 */
    public SourceDescriptor(String provider, Mode mode, AsOfMode asOf, CostTier costTier,
                            String authEnv, String notes) {
        this(provider, mode, asOf, costTier, Set.of(), null, null, null, null, authEnv, notes);
    }

    /** 兼容旧调用（7 参数）：保留写库市场，但数据语义未声明（不允许写库）。 */
    public SourceDescriptor(String provider, Mode mode, AsOfMode asOf, CostTier costTier,
                            Set<Market> writeBackMarkets, String authEnv, String notes) {
        this(provider, mode, asOf, costTier, writeBackMarkets, null, null, null, null, authEnv, notes);
    }

    public SourceDescriptor {
        if (provider == null || provider.isBlank()) provider = "unknown";
        if (mode == null) mode = Mode.LIVE;
        if (asOf == null) asOf = AsOfMode.NONE;
        if (costTier == null) costTier = CostTier.FREE;
        writeBackMarkets = writeBackMarkets == null ? Set.of() : Set.copyOf(writeBackMarkets);
        if (currency != null && currency.isBlank()) currency = null;
        if (authEnv != null && authEnv.isBlank()) authEnv = null;
        if (notes == null) notes = "";
    }

    /** 默认描述：实时源、不支持 asOf、免费、不写库、未声明数据语义、无需认证、无备注。 */
    public static SourceDescriptor live(String provider) {
        return new SourceDescriptor(provider, Mode.LIVE, AsOfMode.NONE, CostTier.FREE,
            Set.of(), null, null, null, null, null, "");
    }
}
