package com.jujin.agent.quant.precompute;

import com.jujin.agent.storage.port.CaliberPort;
import com.jujin.agent.storage.port.FactorCaliber;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 成交额元→万元迁移后，旧因子口径必须被显式失效：
 * 增量预计算拒绝在过期口径上继续，避免静默使用旧值。
 */
class FactorCaliberInvalidationTest {

    private static FactorPrecomputeService service(CaliberPort caliberStore) {
        return new FactorPrecomputeService(null, null, null, null, null, caliberStore,
            null, null, null, null, null, null, null);
    }

    @Test
    void staleCaliberBlocksIncremental() {
        // quote 侧已确认万元（否则会先撞上"成交额单位未确认"）；factor 侧仍是过期口径。
        var stale = new CaliberPort() {
            @Override public String caliber(String dbName, String key) {
                return com.jujin.agent.storage.StoragePaths.DB_QUOTE.equals(dbName)
                    ? com.jujin.agent.storage.port.QuoteUnits.WAN
                    : FactorCaliber.STALE_AMOUNT_WAN;
            }
            @Override public void putCaliber(String dbName, String key, String value) {}
        };
        var ex = assertThrows(IllegalStateException.class, () ->
            service(stale).precomputeIncremental(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 1, 2)));
        assertTrue(ex.getMessage().contains("全量"), ex.getMessage());
    }

    @Test
    void currentCaliberIsNotStale() {
        assertFalse(FactorCaliber.isStale(FactorCaliber.CURRENT));
        assertTrue(FactorCaliber.isStale(FactorCaliber.STALE_AMOUNT_WAN));
        assertTrue(FactorCaliber.isStale(null), "旧库没有 caliber 标记也视为过期");
    }
}
