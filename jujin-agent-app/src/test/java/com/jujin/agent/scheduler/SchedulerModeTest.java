package com.jujin.agent.scheduler;

import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class SchedulerModeTest {

    private static final String TTL_KEY = "agent.scheduler.lease.ttl-seconds";

    @AfterEach
    void clear() {
        System.clearProperty(SchedulerMode.MODE_KEY);
        System.clearProperty(SchedulerMode.ENABLED_KEY);
        System.clearProperty(TTL_KEY);
    }

    private static SymbolSource source(Map<String, String> values) {
        return SymbolSource.of(new CoercerDefault(), SymbolProvider.of(() -> values, 0));
    }

    @Test
    void defaultsToAutoAndLegacyFalseIsOff() {
        assertEquals(SchedulerMode.AUTO, SchedulerMode.resolve(source(Map.of())));
        assertEquals(SchedulerMode.OFF,
            SchedulerMode.resolve(source(Map.of(SchedulerMode.ENABLED_KEY, "false"))));
    }

    @Test
    void schedulerSettingsUsesSyspropAndMapsEnvAlias() {
        assertEquals("AGENT_SCHEDULER_LEASE_TTL_SECONDS", SchedulerSettings.envName(TTL_KEY));
        System.setProperty(TTL_KEY, "45");
        assertEquals("45", SchedulerSettings.get(source(Map.of(TTL_KEY, "30")), TTL_KEY, "30"),
            "sysprop 必须优先于 config 文件");
    }

    @Test
    void explicitModeWinsAndIsValidated() {
        assertEquals(SchedulerMode.FORCE, SchedulerMode.resolve(
            source(Map.of(SchedulerMode.MODE_KEY, "force", SchedulerMode.ENABLED_KEY, "false"))));
        assertEquals(SchedulerMode.OFF, SchedulerMode.resolve(
            source(Map.of(SchedulerMode.MODE_KEY, "OFF"))));
        assertThrows(IllegalArgumentException.class,
            () -> SchedulerMode.resolve(source(Map.of(SchedulerMode.MODE_KEY, "leader"))));
    }
}
