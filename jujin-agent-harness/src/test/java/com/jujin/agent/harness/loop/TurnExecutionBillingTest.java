package com.jujin.agent.harness.loop;

import com.jujin.agent.runtime.billing.AgentBill;
import com.jujin.agent.runtime.core.ModelUsage;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertSame;

/** 账单是 TurnExecution.Result 的一部分，不能在结果传递时丢掉。 */
class TurnExecutionBillingTest {

    @Test
    void resultCarriesAgentBilling() {
        var bill = new AgentBill(new BigDecimal("0.42"), "CNY", "2026-11-14",
            new ModelUsage(100, 20, 0, 0), List.of());
        var result = new TurnExecution.Result("答", false, "MODEL_DONE", 1, 0, 0,
            List.of(), List.of(), null, bill);

        assertSame(bill, result.billing());
    }
}
