package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.storage.Board;
import com.jujin.agent.storage.Exchange;
import com.jujin.agent.storage.Market;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 一次性导入 stocks.jsonl + stock_info.jsonl 到 cloud_stock；按 code 合并。 */
public final class StockJsonlImporter {

    public record Report(int stocksRead, int infoRead, int upserted, int skipped) {}

    private record Row(String code, String name, String market, String exchange, String board,
                       String area, String industry, List<String> concepts) {}

    private final CloudDatabase database;

    public StockJsonlImporter(CloudDatabase database) {
        this.database = database;
    }

    public Report importFiles(Path stocksFile, Path stockInfoFile) throws IOException {
        Map<String, Row> byCode = new LinkedHashMap<>();
        int stocksRead = 0;
        int infoRead = 0;
        if (stocksFile != null && Files.isRegularFile(stocksFile)) {
            for (String line : Files.readAllLines(stocksFile, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.startsWith("{\"_meta\"")) continue;
                var obj = JsonUtils.parseObject(line);
                if (obj == null) continue;
                String code = obj.getString("code");
                String name = obj.getString("name");
                if (code == null || code.isBlank() || name == null || name.isBlank()) continue;
                String market = string(obj, "market", Market.detect(code).name());
                String exchange = string(obj, "exchange", Exchange.detect(code).name());
                String board = string(obj, "board", Board.detect(code).name());
                String area = string(obj, "area", "");
                // 旧版 stocks.jsonl 曾把接口 f15（现价）写进 area；纯数字不是地区。
                if (area.strip().matches("\\d+(\\.\\d+)?")) area = "";
                byCode.put(code, new Row(code, name, market, exchange, board, area, "", List.of()));
                stocksRead++;
            }
        }
        if (stockInfoFile != null && Files.isRegularFile(stockInfoFile)) {
            for (String line : Files.readAllLines(stockInfoFile, StandardCharsets.UTF_8)) {
                if (line.isBlank() || line.startsWith("{\"_meta\"")) continue;
                var obj = JsonUtils.parseObject(line);
                if (obj == null) continue;
                String code = obj.getString("code");
                if (code == null || code.isBlank()) continue;
                List<String> concepts = strings(obj.getArray("conceptTags"));
                String industry = string(obj, "industry", "");
                var old = byCode.get(code);
                byCode.put(code, old == null
                    ? new Row(code, code, Market.detect(code).name(),
                        Exchange.detect(code).name(), Board.detect(code).name(), "",
                        industry, concepts)
                    : new Row(old.code(), old.name(), old.market(), old.exchange(), old.board(),
                        old.area(), industry.isBlank() ? old.industry() : industry,
                        concepts.isEmpty() ? old.concepts() : concepts));
                infoRead++;
            }
        }
        int upserted = 0;
        int skipped = 0;
        for (Row row : byCode.values()) {
            if (row.code() == null || row.name() == null) {
                skipped++;
                continue;
            }
            database.db().execute("""
                INSERT INTO cloud_stock(code,name,market,exchange,board,area,industry,concepts,updated_at)
                VALUES (?,?,?,?,?,?,?,?,CURRENT_TIMESTAMP)
                ON CONFLICT (code) DO UPDATE SET
                    name=CASE WHEN EXCLUDED.name <> EXCLUDED.code
                              THEN EXCLUDED.name ELSE cloud_stock.name END,
                    market=EXCLUDED.market,
                    exchange=EXCLUDED.exchange,
                    board=EXCLUDED.board,
                    area=EXCLUDED.area,
                    industry=CASE WHEN EXCLUDED.industry <> ''
                                  THEN EXCLUDED.industry ELSE cloud_stock.industry END,
                    concepts=CASE WHEN EXCLUDED.concepts <> '[]'
                                  THEN EXCLUDED.concepts ELSE cloud_stock.concepts END,
                    updated_at=EXCLUDED.updated_at
                """, row.code(), row.name(), row.market(), row.exchange(), row.board(),
                row.area(), row.industry(), JsonUtils.toJson(row.concepts()));
            upserted++;
        }
        return new Report(stocksRead, infoRead, upserted, skipped);
    }

    private static String string(JsonObject obj, String key, String fallback) {
        String value = obj.getString(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static List<String> strings(JsonArray array) {
        if (array == null || array.isEmpty()) return List.of();
        var out = new ArrayList<String>();
        for (int i = 0; i < array.size(); i++) {
            String value = array.getString(i);
            if (value != null && !value.isBlank()) out.add(value);
        }
        return List.copyOf(out);
    }
}
