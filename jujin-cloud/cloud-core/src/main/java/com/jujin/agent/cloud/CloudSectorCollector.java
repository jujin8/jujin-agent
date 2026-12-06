package com.jujin.agent.cloud;

import com.jujin.agent.market.client.EastMoneyRateLimiter;
import com.jujin.agent.storage.DataUtils;
import com.jujin.agent.storage.model.SectorEntry;
import com.jujin.agent.storage.port.SectorWritePort;
import com.jujin.freeway.commons.json.JsonArray;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * Cloud 板块采集：东财 push2 行业/概念榜单，归一成 {@link SectorEntry} 后写 PostgreSQL。
 *
 * <p>与 {@link CloudSectorDeriver} 共用同一套内容口径：change_pct 为百分比、
 * stock_count 为上涨+下跌+平盘家数、leader 为领涨股名称。采集失败返回 0，
 * 调用方回退到派生，不伪装成功。
 */
public final class CloudSectorCollector {

    private static final Logger LOG = LoggerFactory.getLogger(CloudSectorCollector.class);
    private static final String URL = "https://push2.eastmoney.com/api/qt/clist/get";

    private final EastMoneyRateLimiter eastmoney;
    private final SectorWritePort writer;

    @Inject
    public CloudSectorCollector(EastMoneyRateLimiter eastmoney, SectorWritePort writer) {
        this.eastmoney = eastmoney;
        this.writer = writer;
    }

    /** 采行业+概念，写 source=eastmoney；返回写入条目数。 */
    public int collect(LocalDate date) {
        int n = collectType("industry", "m:90+t:2", date);
        n += collectType("concept", "m:90+t:3", date);
        return n;
    }

    private int collectType(String type, String fs, LocalDate date) {
        try {
            var entries = fetch(fs);
            if (entries.isEmpty()) return 0;
            writer.append("eastmoney", type, date, entries);
            LOG.info("[cloud] 板块采集 {} {} 条", type, entries.size());
            return entries.size();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return 0;
        } catch (Exception e) {
            LOG.warn("[cloud] 板块采集 {} 失败: {}", type, e.getMessage());
            return 0;
        }
    }

    /** 拉取并归一化一个板块类型；空结果表示上游不可用或无数据。 */
    List<SectorEntry> fetch(String fs) throws Exception {
        String url = URL + "?pn=1&pz=200&po=1&np=1&fltt=2&invt=2&fid=f3&fs=" + fs
            + "&fields=f3,f12,f14,f104,f105,f106,f128";
        var req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(15))
            .header("User-Agent", DataUtils.UA)
            .header("Referer", "https://quote.eastmoney.com/")
            .GET().build();
        HttpResponse<String> resp = eastmoney.send(req);
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("push2 HTTP " + resp.statusCode());
        }
        return parse(resp.body());
    }

    static List<SectorEntry> parse(String body) {
        JsonObject root = JsonUtils.parseObject(body);
        JsonObject data = root == null ? null : root.getObject("data");
        Object diff = data == null ? null : data.get("diff");
        if (!(diff instanceof JsonArray arr)) return List.of();
        var byName = new LinkedHashMap<String, SectorEntry>();
        for (int i = 0; i < arr.size(); i++) {
            var item = arr.getObject(i);
            if (item == null) continue;
            String name = item.getString("f14");
            if (name == null || name.isBlank()) continue;
            name = name.strip();
            Double change = item.getDouble("f3");
            String leader = item.getString("f128");
            var entry = new SectorEntry(name,
                change == null || !Double.isFinite(change) ? 0.0 : change,
                stockCount(item),
                leader == null || leader.isBlank() ? "" : leader.strip());
            byName.put(name, entry);
        }
        return List.copyOf(byName.values());
    }

    private static int stockCount(JsonObject item) {
        return intOf(item.get("f104")) + intOf(item.get("f105")) + intOf(item.get("f106"));
    }

    private static int intOf(Object value) {
        return value instanceof Number n ? n.intValue() : 0;
    }
}
