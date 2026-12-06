package com.jujin.agent.storage.port;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashSet;

import static org.junit.jupiter.api.Assertions.*;

class L0RuleTest {

    @Test
    void catalogHasStableUniqueDisplayNamesAndGroups() {
        var rules = L0Rule.values();
        assertEquals(12, rules.length);
        var names = new HashSet<String>();
        for (var rule : rules) {
            assertFalse(rule.displayName().isBlank(), rule.name());
            assertFalse(rule.description().isBlank(), rule.name());
            assertTrue(names.add(rule.displayName()), "重复规则名: " + rule.displayName());
            assertNotNull(rule.group());
        }
        assertTrue(Arrays.stream(rules).anyMatch(r -> r.group() == L0Rule.Group.COMPLETENESS));
        assertTrue(Arrays.stream(rules).anyMatch(r -> r.group() == L0Rule.Group.ADJUSTMENT));
        assertTrue(Arrays.stream(rules).anyMatch(r -> r.group() == L0Rule.Group.SECTOR));
    }

    @Test
    void exactUserFacingNamesArePreserved() {
        assertEquals("行情: OHLC 关系", L0Rule.OHLC_RELATION.displayName());
        assertEquals("复权: 累计因子倒退", L0Rule.ADJ_REGRESSION.displayName());
        assertEquals("板块: 涨跌幅越界", L0Rule.SECTOR_CHANGE_RANGE.displayName());
        assertEquals("行情: 最新交易日无个股日线",
            L0Rule.MISSING_LATEST_STOCK_BARS.displayName());
    }
}
