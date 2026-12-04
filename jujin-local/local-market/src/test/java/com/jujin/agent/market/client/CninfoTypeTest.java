package com.jujin.agent.market.client;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CninfoTypeTest {

    @Test
    void mapsOfficialBusinessCodes() {
        assertEquals("年报", CninfoType.categoryOf("01010503||010112||010115||010301"));
        assertEquals("半年报", CninfoType.categoryOf("01010503||010113||010303"));
        assertEquals("一季报", CninfoType.categoryOf("01010503||010305"));
        assertEquals("三季报", CninfoType.categoryOf("01010503||010129||010307"));
        assertEquals("业绩预告", CninfoType.categoryOf("01010503||012111"));
        assertEquals("权益分派", CninfoType.categoryOf("01010503||011301"));
        assertEquals("风险提示", CninfoType.categoryOf("01010503||012103"));
        assertEquals("特别处理和退市", CninfoType.categoryOf("01010503||012501||012107"));
        assertEquals("", CninfoType.categoryOf("01010503||010112||010115"));
        assertEquals("", CninfoType.categoryOf(null));
    }

    @Test
    void priorityPicksMoreSpecificCategory() {
        // 年报 + 补充更正同时出现时，年报更具体
        assertEquals("年报", CninfoType.categoryOf("012703||010301"));
        // 退市整理期优先于一般退市
        assertEquals("退市整理期", CninfoType.categoryOf("012501||01011101"));
    }
}
