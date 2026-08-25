package com.jujin.agent.data;

/**
 * 静态配置级联 — {@code sysprop → FREEWAY_sysprop → env → FREEWAY_env}。
 *
 * <p>供容器未就绪场景（static 初始化、bind 门控、无参构造）使用；与 app 模块
 * {@code ConfigBootstrap} 的前四级完全一致（后者额外追加 config.json 兜底并
 * 委托本类）。历史上 TickFlowClient/DataModule/LlmClientDefault 各自手写级联，
 * 顺序与键名规则漂移——现统一于此。
 */
public final class EnvCascade {

    private EnvCascade() {}

    /** 四级级联解析，全部未命中返回 null。 */
    public static String resolve(String key) {
        String v = System.getProperty(key);
        if (v != null && !v.isBlank()) return v;
        v = System.getProperty("FREEWAY_" + key);
        if (v != null && !v.isBlank()) return v;
        v = System.getenv(key);
        if (v != null && !v.isBlank()) return v;
        v = System.getenv("FREEWAY_" + key);
        if (v != null && !v.isBlank()) return v;
        return null;
    }

    /** 四级级联解析，未命中返回默认值。 */
    public static String resolve(String key, String def) {
        String v = resolve(key);
        return v != null ? v : def;
    }
}
