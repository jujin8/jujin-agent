package com.jujin.agent.cloud;

import com.jujin.agent.cloud.adapter.market.CloudStockClassification;


import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.storage.port.StockClassificationPort;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CloudStockClassificationTest {

    private CloudDatabase db;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        db.db().execute("INSERT INTO cloud_stock(code,name,market,industry,concepts) "
            + "VALUES ('600519','贵州茅台','CN','白酒','[\"消费\",\"沪股通\"]')");
        db.db().execute("INSERT INTO cloud_stock(code,name,market,industry,concepts) "
            + "VALUES ('000001','平安银行','CN','银行','[\"金融\"]')");
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void exposesIndustryAndConceptIndexes() {
        var classification = new CloudStockClassification(db);
        assertFalse(classification.isEmpty());
        assertEquals(2, classification.size());
        assertEquals(2, classification.sectors(StockClassificationPort.Kind.INDUSTRY).size());
        assertEquals(2, classification.match(
            StockClassificationPort.Kind.CONCEPT, "消费").size() + 1,
            "消费只匹配 600519；再补一个概念人数断言");
        assertTrue(classification.match(
            StockClassificationPort.Kind.INDUSTRY, "白酒").stream()
            .anyMatch(m -> m.code().equals("600519")));
        assertEquals("白酒", classification.of("600519").orElseThrow().industry());
    }
}
