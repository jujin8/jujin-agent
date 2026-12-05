package com.jujin.agent.market.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CninfoTypeTest {

    @Test
    void mapsBusinessCodesAndUsesPriority() {
        assertEquals("年报", CninfoType.categoryOf("01010503||010301||010112"));
        assertEquals("年报", CninfoType.categoryOf("010112||011305||010301"));
        assertEquals("风险提示", CninfoType.categoryOf("010112||011305"));
        assertEquals("", CninfoType.categoryOf("01010503||010112"));
        assertEquals("", CninfoType.categoryOf(null));
        assertEquals("", CninfoType.categoryOf("  "));
    }
}
