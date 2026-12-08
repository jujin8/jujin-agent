package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class StockJsonlImporterTest {

    @TempDir Path dir;
    private CloudDatabase db;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
    }

    @AfterEach
    void tearDown() {
        if (db != null) db.close();
        PostgresTestSupport.clear();
    }

    @Test
    void mergesCatalogAndEnrichmentByCode() throws Exception {
        Path stocks = dir.resolve("stocks.jsonl");
        Files.writeString(stocks, """
            {"_meta":{"v":1,"kind":"stocks"}}
            {"code":"600519","name":"贵州茅台","market":"CN","exchange":"SH","board":"MAIN","area":"贵州"}
            """, StandardCharsets.UTF_8);
        Path info = dir.resolve("stock_info.jsonl");
        Files.writeString(info, """
            {"_meta":{"v":1,"kind":"stock_info"}}
            {"code":"600519","industry":"白酒","conceptTags":["消费","沪股通"]}
            {"code":"000001","industry":"银行","conceptTags":["金融"]}
            """, StandardCharsets.UTF_8);

        var report = new StockJsonlImporter(db).importFiles(stocks, info);
        assertEquals(1, report.stocksRead());
        assertEquals(2, report.infoRead());
        assertEquals(2, report.upserted());

        var row = db.db().query("SELECT name,industry,concepts FROM cloud_stock WHERE code='600519'")
            .one(com.jujin.freeway.db.Row.class).orElseThrow();
        assertEquals("贵州茅台", row.asString("name"));
        assertEquals("白酒", row.asString("industry"));
        assertTrue(row.asString("concepts").contains("沪股通"));

        var generated = db.db().query("SELECT name FROM cloud_stock WHERE code='000001'")
            .one(com.jujin.freeway.db.Row.class).orElseThrow();
        assertEquals("000001", generated.asString("name"), "只有富化数据时名称用代码占位");

        // 只重跑名录不能把已有的行业/概念清空。
        new StockJsonlImporter(db).importFiles(stocks, null);
        var preserved = db.db().query("SELECT name,industry,concepts FROM cloud_stock "
                + "WHERE code='600519'").one(com.jujin.freeway.db.Row.class).orElseThrow();
        assertEquals("贵州茅台", preserved.asString("name"));
        assertEquals("白酒", preserved.asString("industry"));
        assertTrue(preserved.asString("concepts").contains("沪股通"));
    }
}
