package com.jujin.agent.market.collect;

import com.jujin.agent.market.client.EastMoneyRateLimiter;
import com.jujin.agent.market.client.SignalDataClient;
import com.jujin.agent.storage.DataUtils;
import com.jujin.agent.storage.model.SectorEntry;
import com.jujin.agent.storage.port.SectorWritePort;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 板块榜单采集（engine 共享实现）：东财 push2 行业/概念 → {@link SectorEntry}。
 *
 * <p>local/cloud 只绑定自己的 {@link SectorWritePort}；板块派生、回填和
 * 宿主回退不在这里。
 */
public final class SectorBoardCollector {

    private static final Logger LOG = LoggerFactory.getLogger(SectorBoardCollector.class);
    private static final String URL = "https://push2.eastmoney.com/api/qt/clist/get";

    private final EastMoneyRateLimiter eastmoney;
    private final SectorWritePort writer;

    @Inject
    public SectorBoardCollector(EastMoneyRateLimiter eastmoney, SectorWritePort writer) {
        this.eastmoney = eastmoney;
        this.writer = writer;
    }

    /** 采行业 + 概念；返回写入条目数。 */
    public int collect(LocalDate date, int pageSize) throws Exception {
        return collectIndustry(date, pageSize) + collectConcepts(date, pageSize);
    }

    public int collectIndustry(LocalDate date, int pageSize) throws Exception {
        return collectType("industry", "m:90+t:2", date, pageSize);
    }

    public int collectConcepts(LocalDate date, int pageSize) throws Exception {
        return collectType("concept", "m:90+t:3", date, pageSize);
    }

    private int collectType(String type, String fs, LocalDate date, int pageSize) throws Exception {
        var entries = fetch(fs, pageSize);
        if (entries.isEmpty()) return 0;
        writer.append("eastmoney", type, date, entries);
        LOG.info("[sector] 采集 {} {} 条", type, entries.size());
        return entries.size();
    }

    List<SectorEntry> fetch(String fs, int pageSize) throws IOException, InterruptedException {
        String url = URL + "?pn=1&pz=" + Math.max(1, pageSize)
            + "&po=1&np=1&fltt=2&invt=2&fid=f3&fs=" + fs
            + "&fields=f3,f12,f14,f104,f105,f106,f128";
        var req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(15))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://quote.eastmoney.com/")
            .GET().build();
        HttpResponse<String> resp = eastmoney.send(req);
        if (resp.statusCode() != 200) {
            throw new IOException("push2 HTTP " + resp.statusCode());
        }
        return parseConceptList(JsonUtils.parseObject(resp.body()));
    }

    static List<SectorEntry> parseConceptList(JsonObject root) {
        if (root == null) return List.of();
        var data = root.getObject("data");
        var diff = data == null ? null : data.get("diff");
        if (!(diff instanceof JsonArray arr)) return List.of();
        var list = new ArrayList<SectorEntry>();
        for (int i = 0; i < arr.size(); i++) {
            var item = arr.getObject(i);
            if (item == null) continue;
            String name = item.getString("f14");
            if (name == null || name.isBlank()) continue;
            Double change = item.getDouble("f3");
            String leader = item.getString("f128");
            list.add(new SectorEntry(name.strip(),
                change == null || !Double.isFinite(change) ? 0.0 : change,
                SignalDataClient.boardStockCount(item),
                leader == null ? "" : leader.strip()));
        }
        return List.copyOf(list);
    }
}
