package com.jujin.agent.storage.port;

/**
 * L0 数据不变量的共享规则目录。
 *
 * <p>规则名称是用户可见/工具输出的稳定标识；local 与 cloud 只提供各自的 SQL，
 * 不再各自维护一份名称与顺序。SQL 方言差异仍属于宿主实现。
 */
public enum L0Rule {

    OHLC_RELATION("行情: OHLC 关系", Group.BARS,
        "个股 OHLC 关系不成立"),
    NON_POSITIVE_PRICE("行情: 非正价格/负量", Group.BARS,
        "存在非正价格或负成交量"),
    HIGH_BELOW_LOW("行情: high<low", Group.BARS,
        "最高价低于最低价"),
    FUTURE_DATE("行情: 未来日期", Group.BARS,
        "行情日期晚于当前日期"),
    WEEKEND_ROW("行情: 周末行", Group.BARS,
        "周末存在行情行"),
    VOLUME_UNIT("行情: 量单位不一致", Group.BARS,
        "成交量/成交额隐含单位异常"),
    VOLUME_WITHOUT_AMOUNT("行情: 有量无额", Group.BARS,
        "有成交量但没有成交额"),
    INDEX_AMOUNT_UNAVAILABLE("行情: 指数成交额不可用", Group.BARS,
        "指数 K 线没有真实成交额，amt 必须为 0"),
    MISSING_LATEST_STOCK_BARS("行情: 最新交易日无个股日线", Group.COMPLETENESS,
        "最新交易日只有指数/非日线，没有个股日线"),
    ADJ_NON_POSITIVE("复权: 非正因子", Group.ADJUSTMENT,
        "复权因子小于等于 0"),
    ADJ_DUPLICATE("复权: 同日重复", Group.ADJUSTMENT,
        "同一股票同一天有多条复权因子"),
    ADJ_REGRESSION("复权: 累计因子倒退", Group.ADJUSTMENT,
        "累计复权因子出现倒退"),
    SECTOR_CHANGE_RANGE("板块: 涨跌幅越界", Group.SECTOR,
        "板块涨跌幅绝对值超过 20%");

    public enum Group {
        BARS,
        COMPLETENESS,
        ADJUSTMENT,
        SECTOR
    }

    private final String displayName;
    private final Group group;
    private final String description;

    L0Rule(String displayName, Group group, String description) {
        this.displayName = displayName;
        this.group = group;
        this.description = description;
    }

    public String displayName() {
        return displayName;
    }

    public Group group() {
        return group;
    }

    public String description() {
        return description;
    }
}
