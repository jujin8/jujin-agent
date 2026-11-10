package com.jujin.agent.market.collect;

import com.jujin.agent.storage.db.JsonlCacheBase;
import com.jujin.agent.storage.db.PayloadStore;

import com.jujin.agent.market.collect.MarginCache;

import com.jujin.agent.storage.DataUtils;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.agent.market.client.ValuationClient;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import com.jujin.agent.storage.port.ValuationRecord;

/**
 * 估值历史持久缓存 — {@code ~/.jujin-agent/market/valuation/{code}.jsonl}。
 *
 * <p>与 {@link MarginCache} 同款：结构化数字一行一日，供因子引擎按
 * {@code asOf} 截断（分位因子只能看历史，不能看未来）。
 */
public final class ValuationCache extends JsonlCacheBase implements com.jujin.agent.storage.port.ValuationPort {

    private static final Logger LOG = LoggerFactory.getLogger(ValuationCache.class);

    /** 落 `snapshot.db.valuation` —— 原 `market/valuation/<code>.jsonl` 已退役。 */
    private final PayloadStore store;

    @com.jujin.freeway.ioc.annotation.Inject
    public ValuationCache(PayloadStore store) {
        this.store = store;
    }

    /** 写入一批日估值（同日重复写=覆盖语义由读取侧去重）。 */
    public void append(String code, List<ValuationClient.Valuation> rows) {
        if (rows == null || rows.isEmpty()) return;
        var sb = new StringBuilder();
        for (var r : rows) {
            sb.append("{\"date\":\"").append(r.date()).append('"');
            appendNum(sb, "peTtm", r.peTtm());
            appendNum(sb, "pbMrq", r.pbMrq());
            appendNum(sb, "psTtm", r.psTtm());
            appendNum(sb, "pcfOcfTtm", r.pcfOcfTtm());
            appendNum(sb, "totalMcap", r.totalMcap());
            sb.append("}\n");
        }
        store.appendLines("valuation", code, sb.toString());
    }

    private static void appendNum(StringBuilder sb, String key, BigDecimal v) {
        if (v == null) return;
        sb.append(',').append('"').append(key).append("\":").append(v.stripTrailingZeros().toPlainString());
    }

    /** 截至 asOf 的估值序列（升序）。 */
    public List<ValuationRecord> query(String code, LocalDate asOf) {
        var out = new ArrayList<ValuationRecord>();
        var rows = store.all("valuation", code);
        if (rows.isEmpty()) return out;
        {
            for (var row : rows) {
                String line = row.payload();
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    if (obj == null) continue;
                    String ds = obj.getString("date");
                    if (ds == null) continue;
                    LocalDate d = LocalDate.parse(ds);
                    if (d.isAfter(asOf)) continue;
                    out.add(new ValuationRecord(d,
                        bd(obj, "peTtm"), bd(obj, "pbMrq"), bd(obj, "psTtm"),
                        bd(obj, "pcfOcfTtm"), bd(obj, "totalMcap")));
                } catch (Exception ignored) {}
            }
        }
        out.sort((a, b) -> a.date().compareTo(b.date()));
        return out;
    }

    /** 最新日期（新鲜度判定）。 */
    public Optional<LocalDate> latestDate(String code) {
        return store.latest("valuation", code);
    }

    private static BigDecimal bd(JsonObject obj, String key) {
        return obj.getBigDecimal(key);
    }



}
