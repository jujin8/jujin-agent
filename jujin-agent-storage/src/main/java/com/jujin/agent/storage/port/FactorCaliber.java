package com.jujin.agent.storage.port;

/**
 * 预计算因子的**业务口径**标记（与 DDL 版本无关，存 factor.db 的 {@code app_meta}）。
 *
 * <p>2026-11：行情成交额由「元」改为「万元」后，旧 factor.db 的派生值（尤其流动性标记与
 * snapshot amount）与新口径不一致。迁移会把本标记置为 {@link #STALE_AMOUNT_WAN}；
 * 下一次全量预计算看到"非当前口径"会先清库再全量重算，成功后写回 {@link #CURRENT}。
 */
public final class FactorCaliber {

    private FactorCaliber() {}

    public static final String KEY = "caliber:factors";

    /** 当前口径：成交额万元、成交量手（对应 factor DATA_VERSION v7）。 */
    public static final String CURRENT = "amount=wan|volume=lots|v7";

    /** 成交额单位迁移后的过期标记。 */
    public static final String STALE_AMOUNT_WAN = "stale:amount-wan";

    public static boolean isCurrent(String caliber) {
        return CURRENT.equals(caliber);
    }

    /** 是否为"需要全量重算"的过期标记（含未知旧值）。 */
    public static boolean isStale(String caliber) {
        return !isCurrent(caliber);
    }
}
