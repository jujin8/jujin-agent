package com.jujin.agent.cloud.imports;

import com.jujin.agent.cloud.CloudStartup;


import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.StockJsonlImporter;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import java.nio.file.Path;

/** 一次性导入 stocks.jsonl / stock_info.jsonl 到 cloud_stock。 */
public final class StockJsonlImportApp {

    private StockJsonlImportApp() {}

    public static void main(String[] args) throws Exception {
        Path stocks = null;
        Path info = null;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--stocks" -> stocks = Path.of(args[++i]);
                case "--stock-info" -> info = Path.of(args[++i]);
                default -> throw new IllegalArgumentException(
                    "用法: [--stocks stocks.jsonl] [--stock-info stock_info.jsonl]");
            }
        }
        if (stocks == null && info == null) {
            throw new IllegalArgumentException("至少提供一个输入文件");
        }
        CloudStartup.prepare();
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        try (var database = new CloudDatabase(symbols)) {
            var report = new StockJsonlImporter(database).importFiles(stocks, info);
            System.out.printf("stock catalog: stocks=%d info=%d upserted=%d skipped=%d%n",
                report.stocksRead(), report.infoRead(), report.upserted(), report.skipped());
        }
    }
}
