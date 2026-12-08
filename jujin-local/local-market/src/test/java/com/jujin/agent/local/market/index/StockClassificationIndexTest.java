package com.jujin.agent.local.market.index;

import com.jujin.agent.config.StoreFormat;
import com.jujin.agent.storage.port.StockClassificationPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class StockClassificationIndexTest {

    @Test
    void buildsReverseIndexFromStockInfo(@TempDir Path dir) throws Exception {
        Files.createDirectories(dir.resolve("market"));
        Files.writeString(dir.resolve("market/stocks.jsonl"), String.join("\n",
            StoreFormat.metaLine("stocks", 1),
            "{\"code\":\"600519\",\"name\":\"贵州茅台\",\"market\":\"CN\",\"board\":\"MAIN\"}",
            "{\"code\":\"000001\",\"name\":\"平安银行\",\"market\":\"CN\",\"board\":\"MAIN\"}",
            "{\"code\":\"600000\",\"name\":\"浦发银行\",\"market\":\"CN\",\"board\":\"MAIN\"}",
            "{\"code\":\"300750\",\"name\":\"宁德时代\",\"market\":\"CN\",\"board\":\"GEM\"}",
            ""));
        Files.writeString(dir.resolve("market/stock_info.jsonl"), String.join("\n",
            StoreFormat.metaLine("stock_info", 1),
            info("600519", "白酒", List.of("白酒概念", "沪股通")),
            info("000001", "银行Ⅱ", List.of("融资融券", "银行")),
            info("600000", "银行Ⅱ", List.of("融资融券")),
            info("300750", "电池", List.of("锂电池概念", "新能源汽车")),
            // 不在股票目录里的记录（退市/非 CN 残留）应被忽略
            info("999999", "幽灵行业", List.of("幽灵概念")),
            ""));

        var enricher = new StockInfoEnricher(dir, null);
        enricher.warmup();
        var index = new StockInfoIndex(dir, null);
        var classification = new StockClassificationIndex(enricher, index);

        assertFalse(classification.isEmpty());
        assertEquals(4, classification.size(), "只保留股票目录里的 CN 股票");

        var industries = classification.sectors(StockClassificationPort.Kind.INDUSTRY);
        assertEquals("银行Ⅱ", industries.get(0).name());
        assertEquals(2, industries.get(0).count());
        assertEquals(3, industries.size());

        var bank = classification.match(StockClassificationPort.Kind.INDUSTRY, "银行");
        assertEquals(List.of("000001", "600000"),
            bank.stream().map(StockClassificationPort.Member::code).toList());
        assertEquals("银行Ⅱ", bank.get(0).industry());

        var baijiu = classification.match(StockClassificationPort.Kind.CONCEPT, "白酒");
        assertEquals(1, baijiu.size());
        assertEquals("600519", baijiu.get(0).code());

        var margin = classification.codes(StockClassificationPort.Kind.CONCEPT, "融资融券");
        assertEquals(2, margin.size());
        assertTrue(margin.contains("000001") && margin.contains("600000"));

        assertEquals("白酒", classification.of("600519").orElseThrow().industry());
        assertTrue(classification.of("999999").isEmpty());
        assertEquals(0, classification.match(StockClassificationPort.Kind.INDUSTRY, "不存在").size());
        assertEquals(0, classification.codes(StockClassificationPort.Kind.CONCEPT, "").size());
    }

    private static String info(String code, String industry, List<String> tags) {
        var sb = new StringBuilder();
        sb.append("{\"code\":\"").append(code).append("\",\"industry\":\"")
            .append(industry).append("\",\"conceptTags\":[");
        for (int i = 0; i < tags.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append('"').append(tags.get(i)).append('"');
        }
        return sb.append("],\"enrichedAt\":\"2026-11-14T00:00:00Z\"}").toString();
    }
}
