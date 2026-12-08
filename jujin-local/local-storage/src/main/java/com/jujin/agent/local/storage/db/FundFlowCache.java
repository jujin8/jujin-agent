package com.jujin.agent.local.storage.db;

import com.jujin.agent.config.DataUtils;
import com.jujin.agent.storage.DatedLine;
import com.jujin.agent.config.StoragePaths;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Date-keyed fund flow cache for point-in-time backtest replay.
 * Files: {@code ~/.jujin-agent/market/fundflow/{code}.jsonl}
 * Each line: {"date":"2026-06-25","content":"..."}
 *
 * <p>Writes are serialized via single-thread executor to prevent line interleaving.
 */
public final class FundFlowCache implements com.jujin.agent.storage.port.FundFlowPort,
    com.jujin.agent.storage.port.FundFlowWritePort {

    private static final Logger LOG = LoggerFactory.getLogger(FundFlowCache.class);

    /** 落 `snapshot.db.fundflow` —— 原 `market/fundflow/<code>.jsonl` 已退役。 */
    private final PayloadStore store;

    @com.jujin.freeway.ioc.annotation.Inject
    public FundFlowCache(PayloadStore store) {
        this.store = store;
    }

    /** Append fund flow data for a stock on a specific date. */
    public void append(String code, String content, LocalDate date) {
        if (content == null || content.isBlank()) return;

        String line = "{\"date\":\"" + date + "\",\"content\":\""
            + DataUtils.escapeJson(content) + "\"}\n";
        store.upsert("fundflow", code, PayloadStore.dateOf(line), line);
    }

    /** 最早日期。 */
    public Optional<LocalDate> earliestDate(String code) {
        return store.earliest("fundflow", code);
    }

    /** 最新日期（新鲜度判定）。 */
    public Optional<LocalDate> latestDate(String code) {
        return store.latest("fundflow", code);
    }

    /** Query fund flow data as-of a specific date. */
    public List<String> query(String code, LocalDate asOf) {
        var results = new ArrayList<String>();
        var rows = store.all("fundflow", code);
        if (rows.isEmpty()) return results;
        {
            for (var row : rows) {
                String line = row.payload();
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    String ds = obj.getString("date");
                    if (ds != null && !LocalDate.parse(ds).isAfter(asOf))
                        results.add(obj.getString("content"));
                } catch (Exception ignored) {}
            }
        }
        return results;
    }

    /**
     * 读取该股票全部资金流行（按日期升序），供批量预计算一次性加载后在内存中按日期截断。
     *
     * <p>对比 {@link #query} 的逐次全文件重读 + 逐行 JSON 解析，
     * 本方法把成本分摊到每股票一次，高频批量场景（预计算 5534×N 次调用）收益显著。
     */
    @Override
    public List<DatedLine> queryAll(String code) {
        var results = new ArrayList<DatedLine>();
        var rows = store.all("fundflow", code);
        if (rows.isEmpty()) return results;
        {
            for (var row : rows) {
                String line = row.payload();
                try {
                    JsonObject obj = JsonUtils.parseObject(line);
                    String ds = obj.getString("date");
                    if (ds != null) {
                        results.add(new DatedLine(LocalDate.parse(ds), obj.getString("content")));
                    }
                } catch (Exception ignored) {}
            }
        }
        // 稳定排序：文件按天追加基本有序，防御乱序（同日期保持原序）
        results.sort(java.util.Comparator.comparing(DatedLine::date));
        return results;
    }

}
