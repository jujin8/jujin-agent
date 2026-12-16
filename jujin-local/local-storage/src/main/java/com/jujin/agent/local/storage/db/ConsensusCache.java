package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.DataUtils;
import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Optional;
import com.jujin.agent.storage.port.ConsensusRecord;
import com.jujin.agent.storage.port.Snapshot;

/**
 * Date-keyed analyst consensus cache (一致预期).
 *
 * <p>Stores EPS/PE/PEG consensus estimates from analysts, stamped with
 * fetch date for tracking how expectations change over time.
 *
 * <p>Files: {@code ~/.jujin-agent/market/consensus/{code}.jsonl}
 * <br>Each line: {"date":"2026-07-05","fiscalYear":"2026","analystCount":12,"eps":2.5,"pe":20.0,"peg":1.2}
 */
public final class ConsensusCache implements com.jujin.agent.storage.port.ConsensusPort,
    com.jujin.agent.storage.port.ConsensusWritePort {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ConsensusCache.class);

    /** 落 `snapshot.db.consensus` —— 原 `market/consensus/<code>.jsonl` 已退役。 */
    private final PayloadStore store;

    @com.jujin.freeway.ioc.annotation.Inject
    public ConsensusCache(PayloadStore store) {
        this.store = store;
    }

    /** Append consensus estimates for a stock (one JSON array payload per fetch date). */
    public void append(String code, LocalDate fetchDate, List<ConsensusRecord> records) {
        if (records == null || records.isEmpty()) return;
        var arr = JsonUtils.array();
        for (var r : records) {
            var o = JsonUtils.object();
            o.put("date", fetchDate.toString());
            o.put("fiscalYear", escape(r.fiscalYear()));
            o.put("analystCount", r.analystCount());
            if (r.eps() != null) o.put("eps", r.eps()); else o.put("eps", null);
            if (r.pe() != null) o.put("pe", r.pe()); else o.put("pe", null);
            if (r.peg() != null) o.put("peg", r.peg()); else o.put("peg", null);
            arr.add(o);
        }
        store.upsert("consensus", code, fetchDate, JsonUtils.toJson(arr));
    }

    /** 兼容旧单对象行与新数组 payload。 */
    private static void forEachRecord(String payload, java.util.function.Consumer<JsonObject> fn) {
        String line = payload == null ? "" : payload.strip();
        if (line.isEmpty()) return;
        if (line.startsWith("[")) {
            var arr = JsonUtils.parseArray(line);
            if (arr == null) return;
            for (int i = 0; i < arr.size(); i++) {
                var o = arr.getObject(i);
                if (o != null) fn.accept(o);
            }
        } else {
            var o = JsonUtils.parseObject(line);
            if (o != null) fn.accept(o);
        }
    }

    /**
     * 结构化读取 — 截至 {@code asOf}（含）的一致预期快照，按采集日升序。
     *
     * <p>现有文件格式是一行一条记录（每条都带采集日 date），读取时按 date 分组为
     * {@link Snapshot}——同一采集日对同一财年的预测只应有一条（重复覆盖会去重）。
     * 这样因子引擎拿到的是"某采集日的全财年预测集合"，可直接算最新两财年增速
     * （EXPECT_PEG）与 20 日修正（EXPECT_REVISION），无需关心文件的物理行布局。
     */
    public List<Snapshot> querySnapshots(String code, LocalDate asOf) {
        // 同一采集日同一财年的重复行（同日重复采集）只保留最后一条 —
        // 否则"最近两财年"会取到同一财年两次，增速恒为 0，EXPECT_PEG 直接失效。
        var byDate = new LinkedHashMap<LocalDate, LinkedHashMap<String, ConsensusRecord>>();
        var rows = store.all("consensus", code);
        if (rows.isEmpty()) return List.of();
        {
            for (var row : rows) {
                forEachRecord(row.payload(), obj -> {
                    try {
                        String ds = obj.getString("date");
                        if (ds == null) return;
                        LocalDate d = LocalDate.parse(ds);
                        if (d.isAfter(asOf)) return;
                        Integer fy = obj.getInt("fiscalYear");
                        Integer cnt = obj.getInt("analystCount");
                        var eps = obj.getBigDecimal("eps");
                        var pe = obj.getBigDecimal("pe");
                        var peg = obj.getBigDecimal("peg");
                        String fyKey = fy != null ? String.valueOf(fy) : "?";
                        byDate.computeIfAbsent(d, k -> new LinkedHashMap<>())
                            .put(fyKey, new ConsensusRecord(fy != null ? String.valueOf(fy) : null,
                                cnt != null ? cnt : 0,
                                eps != null ? eps.doubleValue() : null,
                                pe != null ? pe.doubleValue() : null,
                                peg != null ? peg.doubleValue() : null));
                    } catch (Exception ignored) {}
                });
            }
        }
        var out = new ArrayList<Snapshot>();
        for (var e : byDate.entrySet()) {
            var recs = new ArrayList<>(e.getValue().values());
            recs.sort(java.util.Comparator.comparing(ConsensusRecord::fiscalYear));
            out.add(new Snapshot(e.getKey(), List.copyOf(recs)));
        }
        return out;
    }

    /** Query consensus history as-of a date. Returns formatted strings. */
    public List<String> query(String code, LocalDate asOf) {
        var results = new ArrayList<String>();
        var rows = store.all("consensus", code);
        if (rows.isEmpty()) return results;
        {
            for (var row : rows) {
                forEachRecord(row.payload(), obj -> {
                    try {
                        String ds = obj.getString("date");
                        if (ds != null && !LocalDate.parse(ds).isAfter(asOf)) {
                            String fy = obj.getString("fiscalYear");
                            Integer cnt = obj.getInt("analystCount");
                            var eps = obj.getBigDecimal("eps");
                            var pe = obj.getBigDecimal("pe");
                            results.add(String.format("FY%s %d家 EPS:%.2f PE:%.1f",
                                fy != null ? fy : "?", cnt != null ? cnt : 0,
                                eps != null ? eps.doubleValue() : 0,
                                pe != null ? pe.doubleValue() : 0));
                        }
                    } catch (Exception ignored) {}
                });
            }
        }
        return results;
    }

    /** 最新日期（新鲜度判定）。 */
    public Optional<LocalDate> latestDate(String code) {
        return store.latest("consensus", code);
    }



    /**
     * 一个采集日的全财年预测集合。
     *
     * @param date    采集日（该日东财页面对应的预测值）
     * @param records 各财年预测（fiscalYear 升序）
     */


    private static String escape(String s) { return DataUtils.escapeJson(s); }
}
