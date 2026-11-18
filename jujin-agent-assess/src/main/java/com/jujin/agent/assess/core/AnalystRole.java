package com.jujin.agent.assess.core;

/**
 * 分析师的**角色 ID** —— 唯一的定义处；展示标签在 {@link RoleCatalog}。
 *
 * <p>为什么从各 {@code AnalystX} 类里提出来：{@link RoleCatalog}（角色目录）与
 * {@link InvestStyle}（各风格的角色权重表）都要引用这 7 个角色名，而它们是
 * 位于更低层的"词汇"；把它们留在实现类里，会让 core 反向依赖 {@code assess.analyst}，
 * 进而形成包级环。
 *
 * <p>角色 ID 使用 {@code analyst_<category>}。旧 {@code role_*} 兼容表已删除：
 * 新记录和历史入口都只接受当前 ID，避免两套名字继续漂移。
 */
public final class AnalystRole {

    private AnalystRole() { }

    public static final String TECHNICAL = "analyst_technical";

    public static final String FUNDAMENTALS = "analyst_fundamentals";

    public static final String SENTIMENT = "analyst_sentiment";

    public static final String NEWS = "analyst_news";

    public static final String POLICY = "analyst_policy";

    public static final String LOCKUP = "analyst_lockup";

    public static final String HOT_MONEY = "analyst_hot_money";

    /**
     * 角色 ID → DAG/账本使用的短名：{@code analyst_technical} → {@code technical}。
     */
    public static String shortName(String role) {
        if (role == null) return null;
        return role.startsWith("analyst_")
            ? role.substring("analyst_".length()) : role;
    }
}
