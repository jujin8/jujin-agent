package com.jujin.agent.assess.analyst;

import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.freeway.ioc.symbol.SymbolSpec;

/**
 * 分析师 LLM 预算的运行时配置 —— **唯一允许的静态全局业务配置**。
 *
 * <p>为什么是静态：预算在每次 LLM 调用前都要读（热路径），而 {@link AnalystRuntime}
 * 有 7 个子类、由容器按类型注入；把 {@link SymbolSource} 再穿透到每个子类只会让
 * 构造器更重、测试更碎。按 2026-11-18 审计的口径，静态全局资源必须
 * **由容器启动钩子初始化**，key 解析走同一条 {@link SymbolSource} 链
 * （{@code -D} / 环境变量 / config.json / CLI 都可见），不得在 static 初始化里
 * 直接读环境。
 */
public final class AnalystBudgetConfig {

    public static final String KEY = "LLM_ANALYST_TIMEOUT_SECONDS";
    public static final int DEFAULT_SECONDS = 240;
    /** 低于这个值等于"必然超时"，没有实际意义 —— 与旧实现的 Math.max(10, ...) 同口径。 */
    public static final int MIN_SECONDS = 10;

    public static final SymbolSpec<Integer> SPEC =
        SymbolSpec.of(KEY, Integer.class, DEFAULT_SECONDS, Integer::parseInt);

    private static volatile int seconds = DEFAULT_SECONDS;

    private AnalystBudgetConfig() {}

    /** 容器启动钩子调用；{@code null} = 按默认值复位（测试/离线装配）。 */
    public static void configure(SymbolSource cfg) {
        if (cfg == null) {
            seconds = DEFAULT_SECONDS;
            return;
        }
        try {
            seconds = Math.max(MIN_SECONDS, cfg.resolve(SPEC));
        } catch (RuntimeException e) {
            // 非法值不阻断启动：预算退回默认，并在启动日志里由调用方打出实际值。
            seconds = DEFAULT_SECONDS;
        }
    }

    public static int seconds() { return seconds; }

    /** 测试复位（生产只在启动钩子里调 {@link #configure}）。 */
    public static void reset() { seconds = DEFAULT_SECONDS; }
}
