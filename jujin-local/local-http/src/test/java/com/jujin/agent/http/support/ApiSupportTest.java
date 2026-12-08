package com.jujin.agent.http.support;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** HTTP 参数收口：风格 id 只接受 canonical 值，历史别名不得静默回退。 */
class ApiSupportTest {

    @Test
    void canonicalStyleIsNormalized() {
        assertEquals("value", ApiSupport.investStyleParam(null));
        assertEquals("value", ApiSupport.investStyleParam("  "));
        assertEquals("momentum", ApiSupport.investStyleParam("MOMENTUM"));
        assertEquals("garp", ApiSupport.investStyleParam("Garp"));
    }

    @Test
    void historicalAliasIs400() {
        var e = assertThrows(ApiException.class, () -> ApiSupport.investStyleParam("trend"));
        assertEquals(400, e.status());
        assertTrue(e.getMessage().contains("未知投资风格"), e.getMessage());
    }
}
