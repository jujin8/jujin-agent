package com.jujin.agent.assess.core;

import java.util.Map;

/**
 * 分析师的**角色名与展示名** —— 唯一的定义处。
 *
 * <p>为什么从各 {@code AnalystX} 类里提出来：{@link AnalystRegistry}（角色清单）与
 * {@link InvestStyle}（各风格的角色权重表）都要引用这 7 个角色名，而它们是
 * 位于更低层的"词汇"；把它们留在实现类里，会让 core 反向依赖 {@code assess.analyst}，
 * 进而形成包级环。
 *
 * <p>角色 ID 使用 {@code analyst_<category>}；旧数据里的 {@code role_*} 只在读取入口
 * 通过 {@link #canonical(String)} / {@link #shortName(String)} 归一，不再作为新 ID 使用。
 */
public final class AnalystRole {

    private AnalystRole() { }

    public static final String TECHNICAL = "analyst_technical";
    public static final String TECHNICAL_LABEL = "技术面";

    public static final String FUNDAMENTALS = "analyst_fundamentals";
    public static final String FUNDAMENTALS_LABEL = "基本面";

    public static final String SENTIMENT = "analyst_sentiment";
    public static final String SENTIMENT_LABEL = "情绪";

    public static final String NEWS = "analyst_news";
    public static final String NEWS_LABEL = "新闻";

    public static final String POLICY = "analyst_policy";
    public static final String POLICY_LABEL = "政策";

    public static final String LOCKUP = "analyst_lockup";
    public static final String LOCKUP_LABEL = "解禁";

    public static final String HOT_MONEY = "analyst_hot_money";
    public static final String HOT_MONEY_LABEL = "游资";

    /** 旧角色 ID → 新角色 ID；只用于读历史数据，不能拿来生成新记录。 */
    private static final Map<String, String> LEGACY = Map.of(
        "role_market", TECHNICAL,
        "role_fundamentals", FUNDAMENTALS,
        "role_sentiment", SENTIMENT,
        "role_news", NEWS,
        "role_policy", POLICY,
        "role_lockup", LOCKUP,
        "role_hot_money", HOT_MONEY
    );

    /** 把旧角色 ID 归一成当前 ID；未知名字原样返回。 */
    public static String canonical(String role) {
        return role == null ? null : LEGACY.getOrDefault(role, role);
    }

    /**
     * 角色 ID → DAG/账本使用的短名。
     *
     * <p>同时兼容旧数据：{@code role_market} → {@code technical}，
     * {@code analyst_technical} → {@code technical}。
     */
    public static String shortName(String role) {
        String canonical = canonical(role);
        if (canonical == null) return null;
        return canonical.startsWith("analyst_")
            ? canonical.substring("analyst_".length()) : canonical;
    }
}
