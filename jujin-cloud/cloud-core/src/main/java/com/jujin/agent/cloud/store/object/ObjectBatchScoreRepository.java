package com.jujin.agent.cloud.store.object;

import com.jujin.agent.quant.contract.StockScore;
import com.jujin.agent.quant.contract.StockScoreJson;
import com.jujin.agent.quant.score.BatchScoreRepository;
import com.jujin.agent.storage.object.ObjectStoragePort;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;

/** cloud 批量评分结果：共享对象存储，API/任意 Worker 都能读取。 */
public final class ObjectBatchScoreRepository implements BatchScoreRepository {

    private static final String BUCKET = "batch-scores";

    private final ObjectStoragePort objects;

    @Inject
    public ObjectBatchScoreRepository(ObjectStoragePort objects) {
        this.objects = objects;
    }

    @Override
    public List<StockScore> read(LocalDate date) throws IOException {
        var bytes = objects.get(BUCKET, key(date));
        if (bytes.isEmpty()) return List.of();
        var out = new ArrayList<StockScore>();
        for (String line : new String(bytes.get(), StandardCharsets.UTF_8).split("\\R")) {
            String s = line.strip();
            if (s.isBlank()) continue;
            StockScore score = StockScoreJson.parse(s);
            if (score != null) out.add(score);
        }
        return List.copyOf(out);
    }

    @Override
    public void write(LocalDate date, List<StockScore> scores) throws IOException {
        var sb = new StringBuilder(scores.size() * 120);
        for (var s : scores) sb.append(JsonUtils.toJson(s.toJson())).append('\n');
        objects.put(BUCKET, key(date), sb.toString().getBytes(StandardCharsets.UTF_8),
            "application/x-ndjson; charset=utf-8");
    }

    @Override
    public int count(LocalDate date) throws IOException {
        var bytes = objects.get(BUCKET, key(date));
        if (bytes.isEmpty()) return 0;
        int n = 0;
        for (String line : new String(bytes.get(), StandardCharsets.UTF_8).split("\\R")) {
            if (!line.isBlank()) n++;
        }
        return n;
    }

    @Override
    public Optional<LocalDate> latestDateOnOrBefore(LocalDate date) throws IOException {
        return objects.list(BUCKET, "").stream()
            .map(o -> o.key().split("/", 2)[0])
            .filter(n -> n.matches("\\d{4}-\\d{2}-\\d{2}"))
            .map(LocalDate::parse)
            .filter(d -> date == null || !d.isAfter(date))
            .max(Comparator.naturalOrder());
    }

    private static String key(LocalDate date) {
        return date + "/scores.jsonl";
    }
}
