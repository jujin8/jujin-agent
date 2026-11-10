package com.jujin.agent.analyst.core;

/**
 * 分析师的**角色名与展示名** —— 唯一的定义处。
 *
 * <p>为什么从各 {@code AnalystX} 类里提出来：{@link AnalystRegistry}（角色清单）与
 * {@link InvestStyleProfile}（各风格的角色权重表）都要引用这 7 个角色名，而它们是
 * 位于更低层的"词汇"；把它们留在实现类里，会让 core 反向依赖 {@code analyst.analyst}，
 * 进而形成包级环。
 *
 * <p>各实现类的 {@code ROLE}/{@code LABEL} 现在只是这里的别名，调用点无需改。
 */
public final class AnalystRole {

    private AnalystRole() { }

    public static final String MARKET = "role_market";
    public static final String MARKET_LABEL = "技术面";

    public static final String FUNDAMENTALS = "role_fundamentals";
    public static final String FUNDAMENTALS_LABEL = "基本面";

    public static final String SENTIMENT = "role_sentiment";
    public static final String SENTIMENT_LABEL = "情绪";

    public static final String NEWS = "role_news";
    public static final String NEWS_LABEL = "新闻";

    public static final String POLICY = "role_policy";
    public static final String POLICY_LABEL = "政策";

    public static final String LOCKUP = "role_lockup";
    public static final String LOCKUP_LABEL = "解禁";

    public static final String HOT_MONEY = "role_hot_money";
    public static final String HOT_MONEY_LABEL = "游资";
}
