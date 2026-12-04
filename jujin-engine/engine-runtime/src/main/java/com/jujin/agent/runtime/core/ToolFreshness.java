package com.jujin.agent.runtime.core;

/**
 * 工具结果的时效等级 —— 决定跨轮台账如何标注、什么时候必须重新查询。
 *
 * <p>{@link #REALTIME} 的 TTL 为 0：跨轮只能当历史记录，不能作为当前价格/行情依据；
 * 其他等级按 TTL 标注 STALE，但仍允许作为历史证据展开。
 */
public enum ToolFreshness {

    /** 工具没有声明时效（保守：不假装新鲜，也不自动判定过期）。 */
    UNKNOWN("未声明", -1),
    /** 实时行情/报价：下一轮必须重新调用。 */
    REALTIME("实时", 0),
    /** 新闻/检索：默认 1 小时。 */
    NEWS("新闻", 3_600),
    /** 日频数据/简报：默认 24 小时。 */
    DAILY("日频", 86_400),
    /** 周频/低频数据：默认 7 天。 */
    WEEKLY("周频", 604_800),
    /** 静态资料：不因时间过期。 */
    STATIC("静态", -1);

    private final String label;
    private final long ttlSeconds;

    ToolFreshness(String label, long ttlSeconds) {
        this.label = label;
        this.ttlSeconds = ttlSeconds;
    }

    public String label() {
        return label;
    }

    /** 负数 = 没有 TTL；0 = 下一次使用前必须刷新。 */
    public long ttlSeconds() {
        return ttlSeconds;
    }

    public boolean hasTtl() {
        return ttlSeconds >= 0;
    }

    /** 给定证据年龄（秒），是否已超过 TTL。 */
    public boolean expiredAfter(long ageSeconds) {
        return hasTtl() && Math.max(0, ageSeconds) >= ttlSeconds;
    }

    /** 给模型/日志看的 TTL 文本。 */
    public String ttlLabel() {
        if (!hasTtl()) return "无";
        if (ttlSeconds == 0) return "0s（必须刷新）";
        if (ttlSeconds % 86_400 == 0) return (ttlSeconds / 86_400) + "d";
        if (ttlSeconds % 3_600 == 0) return (ttlSeconds / 3_600) + "h";
        if (ttlSeconds % 60 == 0) return (ttlSeconds / 60) + "m";
        return ttlSeconds + "s";
    }
}
