package com.jujin.agent.storage;



/**
 * 静态配置级联 — {@code sysprop → env → FREEWAY_env}。
 *
 * <p>供容器未就绪场景（static 初始化、bind 门控、无参构造）使用；与 app 模块
 * 容器就绪后 {@code AgentConfigLoader} 的前三级完全一致（后者额外追加 config.json 兜底并
 * 委托本类）。历史上 TickFlowClient/DataModule/LlmClientDefault 各自手写级联，
 * 顺序与键名规则漂移——现统一于此。
 *
 * <p>与框架对齐说明：框架 sysprop 层只认精确键（{@code -DFREEWAY_x} 在容器侧
 * 不可见），env 映射只处理 {@code FREEWAY_} 前缀环境变量且无 raw-env 回退。
 * 因此本级联 <b>没有</b> {@code FREEWAY_} sysprop 层 — 门控期与 {@code @Value}
 * 期看到完全一致的值，避免"门控放行但注入缺失"的静默分叉。
 */
public final class EnvCascade {

    /**
     * 值来自哪一级 —— **和 {@link #resolve} 是同一份顺序**（同一个方法算出来，
     * 所以两者不会漂移）。
     *
     * <p>为什么要暴露它：配置优先级的坑只有一种形态，"我改的这一层没生效、
     * 实际是另一层在答"。日志里没有来源时，这种坑只能靠翻代码猜。
     */
    public enum Layer {
        /** {@code -Dkey=value}。 */
        SYSPROP("-D 系统属性"),
        /** 裸环境变量 {@code key}。 */
        ENV("环境变量"),
        /** {@code FREEWAY_key}。 */
        FREEWAY_ENV("FREEWAY_ 环境变量");

        private final String label;

        Layer(String label) {
            this.label = label;
        }

        /** 人读的层名（日志用）。 */
        public String label() {
            return label;
        }
    }

    /** 三级级联解析，全部未命中返回 null。 */
    public static String resolve(String key) {
        var hit = hit(key);
        return hit == null ? null : hit.value();
    }

    /** 解析 + 层名（日志/排查用）。未命中返回 null。 */
    public static Hit hit(String key) {
        String v = System.getProperty(key);
        if (v != null && !v.isBlank()) return new Hit(v, Layer.SYSPROP);
        v = System.getenv(key);
        if (v != null && !v.isBlank()) return new Hit(v, Layer.ENV);
        v = System.getenv("FREEWAY_" + key);
        if (v != null && !v.isBlank()) return new Hit(v, Layer.FREEWAY_ENV);
        return null;
    }

    /** 一次命中：值 + 来源层。 */
    public record Hit(String value, Layer layer) { }

    /** 四级级联解析，未命中返回默认值。 */
    public static String resolve(String key, String def) {
        String v = resolve(key);
        return v != null ? v : def;
    }
}
