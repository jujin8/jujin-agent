package com.jujin.agent.quant.backtest;

import com.jujin.agent.quant.backtest.trade.AdjustType;
import com.jujin.agent.quant.backtest.trade.EntryMode;
import com.jujin.agent.quant.backtest.trade.ExitReason;
import com.jujin.agent.quant.backtest.trade.Order;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TimingGateTest {

    private final TimingGate gate = new TimingGate(75, 60, 45);

    private static Order.Enter enter(String code, EntryMode mode) {
        return new Order.Enter(code, code, mode, 0, 100.0, "买入");
    }

    private static Order.Exit exit(String code) {
        return new Order.Exit(code, ExitReason.STOP_LOSS, "止损");
    }

    private static Order.Adjust add(String code, double ratio) {
        return new Order.Adjust(code, AdjustType.ADD, ratio, "加仓");
    }

    @Test
    void fullMarket_ordersUnchanged() {
        List<Order> orders = List.of(enter("600001", EntryMode.FULL), exit("600002"), add("600003", 0.2));
        var out = gate.filter(orders, 80);
        assertEquals(3, out.size());
        assertEquals(EntryMode.FULL, ((Order.Enter) out.get(0)).mode());
        assertEquals(0.2, ((Order.Adjust) out.get(2)).deltaRatio(), 1e-9);
    }

    @Test
    void halfBand_enterDowngradedToScaling() {
        var out = gate.filter(List.of(enter("600001", EntryMode.FULL)), 65);
        assertEquals(1, out.size());
        assertEquals(EntryMode.SCALING, ((Order.Enter) out.get(0)).mode());
    }

    @Test
    void cautionBand_enterDowngradedToQuarter() {
        var out = gate.filter(List.of(enter("600001", EntryMode.FULL)), 50);
        assertEquals(1, out.size());
        assertEquals(EntryMode.QUARTER, ((Order.Enter) out.get(0)).mode());
    }

    @Test
    void weakMarket_newOrdersBlockedExitsPass() {
        List<Order> orders = List.of(enter("600001", EntryMode.FULL), exit("600002"), add("600003", 0.2));
        var out = gate.filter(orders, 30);
        assertEquals(1, out.size());  // 仅退出单保留
        assertInstanceOf(Order.Exit.class, out.get(0));
    }

    @Test
    void weakMarket_addScaledHalfOrQuarter() {
        var half = gate.filter(List.of(add("600003", 0.2)), 65);
        assertEquals(0.1, ((Order.Adjust) half.get(0)).deltaRatio(), 1e-9);
        var quarter = gate.filter(List.of(add("600003", 0.2)), 50);
        assertEquals(0.05, ((Order.Adjust) quarter.get(0)).deltaRatio(), 1e-9);
    }

    @Test
    void reduceNeverBlocked() {
        var reduce = new Order.Adjust("600004", AdjustType.REDUCE, 0.3, "减仓");
        var out = gate.filter(List.of(reduce), 10);
        assertEquals(1, out.size());
        assertEquals(0.3, ((Order.Adjust) out.get(0)).deltaRatio(), 1e-9);
    }

    @Test
    void emptyOrdersNoop() {
        assertTrue(gate.filter(List.of(), 20).isEmpty());
    }

    @Test
    void valueAndAiguExempt() {
        assertTrue(TimingGate.exemptStrategy("value"));
        assertTrue(TimingGate.exemptStrategy("aigu"));
        assertFalse(TimingGate.exemptStrategy("momentum"));
        assertFalse(TimingGate.exemptStrategy("garp"));
    }
}