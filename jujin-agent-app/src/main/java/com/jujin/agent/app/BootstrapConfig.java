package com.jujin.agent.app;

/**
 * 启动期配置的**唯一读取点**（容器尚未构建时使用）。
 *
 * <p>业务对象一律注入 / 读取容器 {@code SymbolSource}；这里只服务"应用自己怎么起来"：
 * <ul>
 *   <li>{@link #jarFreshness()}：jar 新鲜度检查必须早于配置加载与容器构建；</li>
 *   <li>{@link #env(String)}：cloud 的数据库/JWT 是 bootstrap 配置，需要在容器创建前
 *       桥接成系统属性。</li>
 * </ul>
 *
 * <p>新增启动期配置请加在这里，并在 {@code ConfigSourceGuardTest} 的例外清单里认领；
 * 不要在业务类里直接 {@code System.getenv}。
 */
public final class BootstrapConfig {

    private BootstrapConfig() {}

    /** jar 新鲜度策略：sysprop {@code jj.jar.freshness} → env {@code JJ_JAR_FRESHNESS} → error。 */
    public static String jarFreshness() {
        String value = System.getProperty("jj.jar.freshness");
        if (value == null || value.isBlank()) value = System.getenv("JJ_JAR_FRESHNESS");
        return value == null || value.isBlank() ? "error" : value.strip();
    }

    /** 容器 bootstrap 需要的裸环境变量（cloud JWT/Postgres 等）。 */
    public static String env(String name) {
        return System.getenv(name);
    }

    /** 容器 bootstrap 需要的系统属性（cloud 桥接前的"是否已显式设置"判断）。 */
    public static String property(String name) {
        return System.getProperty(name);
    }
}
