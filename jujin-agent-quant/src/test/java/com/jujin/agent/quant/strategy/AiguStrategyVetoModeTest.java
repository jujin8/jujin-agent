package com.jujin.agent.quant.strategy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AiguStrategyVetoModeTest {

    @Test
    void parsesSingleAndCompositeModes() {
        assertEquals(AiguStrategy.VetoMode.R1, AiguStrategy.VetoMode.parse("r1"));
        assertEquals(AiguStrategy.VetoMode.INTRADAY, AiguStrategy.VetoMode.parse("intraday"));
        assertEquals(AiguStrategy.VetoMode.SUPPLY, AiguStrategy.VetoMode.parse("supply"));
        assertEquals(AiguStrategy.VetoMode.ALL, AiguStrategy.VetoMode.parse("all"));
        assertEquals(AiguStrategy.VetoMode.MAJORITY, AiguStrategy.VetoMode.parse("2of3"));
        assertEquals(AiguStrategy.VetoMode.ALL3, AiguStrategy.VetoMode.parse("3of3"));
        assertEquals(AiguStrategy.VetoMode.OFF, AiguStrategy.VetoMode.parse("unknown"));
        assertEquals(AiguStrategy.VetoMode.OFF, AiguStrategy.VetoMode.parse(null));
    }
}
