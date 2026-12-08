package com.jujin.agent.cloud.ops;

import com.jujin.agent.cloud.config.CloudStartup;


import com.jujin.agent.cloud.store.CloudDatabase;
import com.jujin.agent.cloud.store.market.CloudDataVersionStore;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.freeway.db.Row;

/** 公共数据集只读盘点：active 版本、行数、ingest 状态分布。 */
public final class CloudDataAuditApp {

    private CloudDataAuditApp() {}

    public static void main(String[] args) throws Exception {
        CloudStartup.prepare();
        var symbols = SymbolSource.of(new CoercerDefault(), SymbolProvider.systemProperties());
        try (var database = new CloudDatabase(symbols)) {
            var db = database.db();
            System.out.printf("%-24s %-12s %-14s %s%n", "dataset", "activeIngest", "dataVersion", "statuses");
            for (Row row : db.query("SELECT dataset, active_ingest_id, data_version "
                    + "FROM cloud_data_version ORDER BY dataset").list(Row.class)) {
                String dataset = row.asString("dataset");
                System.out.printf("%-24s %-12d %-14s %s%n", dataset,
                    row.asLong("active_ingest_id"), row.asString("data_version"),
                    statuses(db, dataset));
            }
            System.out.println();
            var stock = db.query("SELECT COUNT(*) AS n, "
                    + "COUNT(*) FILTER (WHERE industry <> '' OR concepts <> '[]') AS classified "
                    + "FROM cloud_stock").one(Row.class).orElse(null);
            if (stock != null) {
                System.out.printf("stocks total=%d classified=%d%n",
                    stock.asLong("n"), stock.asLong("classified"));
            }
            System.out.println("ingest 状态:");
            for (Row row : db.query("SELECT dataset, status, COUNT(*) AS n "
                    + "FROM cloud_data_ingest GROUP BY dataset, status ORDER BY dataset, status")
                    .list(Row.class)) {
                System.out.printf("  %-24s %-8s %d%n", row.asString("dataset"),
                    row.asString("status"), row.asLong("n"));
            }
        }
    }

    private static String statuses(com.jujin.freeway.db.Database db, String dataset) {
        return db.query("SELECT status, COUNT(*) AS n FROM cloud_data_ingest WHERE dataset = ? "
                + "GROUP BY status ORDER BY status", dataset).list(Row.class).stream()
            .map(r -> r.asString("status") + "=" + r.asLong("n"))
            .reduce((a, b) -> a + "," + b).orElse("-");
    }
}
