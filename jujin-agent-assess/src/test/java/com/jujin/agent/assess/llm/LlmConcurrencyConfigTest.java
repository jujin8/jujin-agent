package com.jujin.agent.assess.llm;

import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 全局 LLM 并发槽位只能由启动钩子从 SymbolSource 配置（不再在 static 初始化读环境）。 */
class LlmConcurrencyConfigTest {

    @AfterEach
    void reset() {
        LlmClientDefault.configureGlobalConcurrency(null);
    }

    private static SymbolSource source(String raw) {
        return SymbolSource.of(new CoercerDefault(),
            SymbolProvider.of(() -> Map.of(LlmClientDefault.MAX_CONCURRENCY_KEY, raw), 0));
    }

    @Test
    void configuresFromSymbolSource() {
        LlmClientDefault.configureGlobalConcurrency(source("3"));
        assertEquals(3, LlmClientDefault.globalConcurrencyPermits());
    }

    @Test
    void invalidValueFallsBackToDefault() {
        LlmClientDefault.configureGlobalConcurrency(source("abc"));
        assertEquals(LlmClientDefault.DEFAULT_MAX_CONCURRENCY,
            LlmClientDefault.globalConcurrencyPermits());
    }

    @Test
    void zeroClampsToOne() {
        LlmClientDefault.configureGlobalConcurrency(source("0"));
        assertEquals(1, LlmClientDefault.globalConcurrencyPermits());
    }
}
