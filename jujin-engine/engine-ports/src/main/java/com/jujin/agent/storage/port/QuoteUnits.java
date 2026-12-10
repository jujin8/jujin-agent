package com.jujin.agent.storage.port;

/**
 * quote.db 的**成交额单位自证标记**（存在 {@code quote.db.app_meta}）。
 *
 * <p>V101 把 {@code bars.amt} 由「元」改为「万元」时，在同一事务里写入
 * {@code amount_unit=wan} —— 数据、迁移账本、标记三者原子。启动校验和预计算
 * 都靠这个标记判断"库里的成交额到底是不是万元"，而不是假设迁移一定成功过。
 *
 * <p>为什么不直接看 DDL 版本：账本记录的是"迁移被执行"，而这个标记记录的是
 * "数据真的处于万元口径"。两者一致才算安全；只信账本会让"迁移跑了一半/被手工改过"
 * 的库被当成万元。
 */
public final class QuoteUnits {

    private QuoteUnits() {}

    /** app_meta 键名。 */
    public static final String KEY = "amount_unit";

    /** 万元口径标记值。 */
    public static final String WAN = "wan";

    /** 成交量口径标记（bars.v 统一为手）。 */
    public static final String VOLUME_KEY = "volume_unit";

    /** 手口径标记值（V102 起；个股本来就是手，指数由股 ÷100）。 */
    public static final String LOT = "lot";

    /** 是否已确认万元口径（缺失/其它值一律 false —— 不确定就不能当万元用）。 */
    public static boolean isWan(String marker) {
        return WAN.equals(marker);
    }

    /** 是否已确认“成交量=手”口径。 */
    public static boolean isLot(String marker) {
        return LOT.equals(marker);
    }
}
