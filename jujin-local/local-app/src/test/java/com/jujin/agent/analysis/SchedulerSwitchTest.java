package com.jujin.agent.analysis;

import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SchedulerSwitchTest {

    private static final String KEY = "agent.scheduler.enabled";

    @AfterEach
    void clear() {
        System.clearProperty(KEY);
    }

    private static SymbolSource source(Map<String, String> values) {
        // 与容器同形：sysprop(5) → AGENT_SCHEDULER_* 别名(10) → 文件(20)
        return SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties(),
            new com.jujin.agent.scheduler.SchedulerEnvAliases(
                com.jujin.agent.scheduler.SchedulerSettings.KEYS),
            SymbolProvider.of(() -> values, SymbolProvider.TIER_FILES));
    }

    @Test
    void defaultIsEnabled() {
        assertTrue(RuntimeWiring.infrastructureSchedulerEnabled(source(Map.of())));
    }

    @Test
    void configCanDisable() {
        assertFalse(RuntimeWiring.infrastructureSchedulerEnabled(
            source(Map.of(KEY, "false"))));
        assertTrue(RuntimeWiring.infrastructureSchedulerEnabled(
            source(Map.of(KEY, "true"))));
    }

    @Test
    void systemPropertyWinsOverConfig() {
        System.setProperty(KEY, "false");
        assertFalse(RuntimeWiring.infrastructureSchedulerEnabled(
            source(Map.of(KEY, "true"))));
    }
}
