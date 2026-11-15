package com.jujin.agent.runtime.billing;

import com.jujin.agent.runtime.core.ModelUsage;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** 价格表/计价：没配置就不出账单，配置了才按非缓存输入 + 输出 + 缓存命中计费。 */
class AgentBillingTest {

    private static final String PRICES = """
        {"stub-model":{"currency":"CNY","inputPer1m":"1.00",
                       "outputPer1m":"2.00","cacheHitPer1m":"0.10"}}
        """;

    @Test
    void quotesKnownModelWithCacheDiscount() {
        var billing = AgentBilling.fromJson(PRICES, "2026-11-15");
        var usage = new ModelUsage(1000, 200, 0, 100);

        var bill = billing.quote("stub-model", usage);

        assertNotNull(bill);
        assertEquals("CNY", bill.currency());
        assertEquals("2026-11-15", bill.priceVersion());
        assertEquals(0, new java.math.BigDecimal("0.00131000").compareTo(bill.amount()));
        assertEquals(1, bill.usageByModel().size());
        assertEquals("stub-model", bill.usageByModel().getFirst().model());
    }

    @Test
    void noPriceOrNoUsageMeansNoBill() {
        var billing = AgentBilling.fromJson(PRICES, "v1");
        assertNull(billing.quote("unknown-model", new ModelUsage(10, 10, 0, 0)));
        assertNull(billing.quote("stub-model", ModelUsage.empty()));
        assertNull(AgentBilling.none().quote("stub-model", new ModelUsage(10, 10, 0, 0)));
    }

    @Test
    void invalidPriceConfigFailsLoudly() {
        assertThrows(IllegalArgumentException.class, () ->
            AgentBilling.fromJson("{\"m\":{\"inputPer1m\":\"1\"}}", "v1"));
        assertThrows(IllegalArgumentException.class, () ->
            AgentBilling.fromJson("{\"m\":{\"currency\":\"CNY\",\"inputPer1m\":\"-1\","
                + "\"outputPer1m\":\"1\",\"cacheHitPer1m\":\"0\"}}", "v1"));
    }
}
