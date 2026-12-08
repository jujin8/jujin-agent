package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.db.Database;
import com.jujin.freeway.ioc.annotation.Inject;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.Optional;

/** PostgreSQL reference 读适配器的公共入口：统一 active ingest 解析。 */
abstract class ReferenceReadSupport {

    protected final Database db;
    protected final CloudDataVersionStore versions;

    protected ReferenceReadSupport(CloudDatabase database, CloudDataVersionStore versions) {
        this.db = database.db();
        this.versions = versions;
    }

    protected Optional<Long> active(String dataset) {
        return versions.active(dataset).map(CloudDataVersionStore.Active::ingestId);
    }

    /** 在线写入首次落地时建立 live ingest；跨副本由 CloudDataVersionStore 原子保证唯一。 */
    protected long ensureLiveIngest(String dataset, String source) {
        return versions.ensureLiveIngest(dataset, source).ingestId();
    }

    protected static BigDecimal bd(JsonObject obj, String key) {
        return obj.getBigDecimal(key);
    }

    protected static Double dbl(BigDecimal value) {
        return value == null ? null : value.doubleValue();
    }

    protected static LocalDate pdfDate(String pdf) {
        if (pdf == null) return null;
        var m = java.util.regex.Pattern
            .compile("finalpage/(\\d{4}-\\d{2}-\\d{2})/").matcher(pdf);
        if (!m.find()) return null;
        try { return LocalDate.parse(m.group(1)); }
        catch (RuntimeException e) { return null; }
    }
}
