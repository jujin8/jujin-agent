package com.jujin.agent.runtime.billing;

import com.jujin.agent.runtime.core.ModelUsage;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** Agent 侧账单值对象：金额、币种、价格版本、按模型用量。 */
class AgentBillTest {

    @Test
    void serializesContractFieldsAndKeepsUsageSeparate() {
        var usage = new ModelUsage(7225, 210, 0, 64);
        var bill = new AgentBill(new BigDecimal("0.42"), "CNY", "2026-11-14", usage,
            List.of(new AgentBill.ModelUsageLine("mimo-v2.6-flash", usage)));

        assertEquals(new BigDecimal("0.42"), bill.amount());
        assertEquals("0.42", bill.toMap().get("amount"));
        assertEquals("CNY", bill.toMap().get("currency"));
        assertEquals("2026-11-14", bill.toMap().get("priceVersion"));
        assertEquals(7225, bill.usage().inputTokens());
        assertEquals("mimo-v2.6-flash", bill.usageByModel().getFirst().model());
        assertFalse(bill.toMap().containsKey("usage"), "usage 由 turn_end 单独携带，不塞进 billing");
    }

    @Test
    void rejectsNegativeAmount() {
        assertThrows(IllegalArgumentException.class, () ->
            new AgentBill(new BigDecimal("-0.01"), "CNY", "v1", ModelUsage.empty(), List.of()));
    }

    @Test
    void rejectsBadCurrencyAndMissingPriceVersion() {
        assertThrows(IllegalArgumentException.class, () ->
            new AgentBill(BigDecimal.ONE, "cny", "v1", ModelUsage.empty(), List.of()));
        assertThrows(IllegalArgumentException.class, () ->
            new AgentBill(BigDecimal.ONE, "CNY", " ", ModelUsage.empty(), List.of()));
    }

    @Test
    void usageByModelIsImmutableAndCannotContainNull() {
        var bill = new AgentBill(BigDecimal.ZERO, "CNY", "v1", ModelUsage.empty(),
            List.of(new AgentBill.ModelUsageLine("m", ModelUsage.empty())));
        assertThrows(UnsupportedOperationException.class, () ->
            bill.usageByModel().add(new AgentBill.ModelUsageLine("x", ModelUsage.empty())));
        assertThrows(IllegalArgumentException.class, () ->
            new AgentBill(BigDecimal.ZERO, "CNY", "v1", ModelUsage.empty(),
                java.util.Arrays.asList((AgentBill.ModelUsageLine) null)));
    }
}
