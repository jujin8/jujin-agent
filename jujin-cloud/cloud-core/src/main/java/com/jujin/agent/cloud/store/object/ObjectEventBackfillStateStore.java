package com.jujin.agent.cloud.store.object;

import com.jujin.agent.market.collect.EventBackfillStateStore;
import com.jujin.agent.market.port.EventBackfillPort;
import com.jujin.agent.storage.object.ObjectStoragePort;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;

/** Durable event-backfill checkpoints in object storage. */
public final class ObjectEventBackfillStateStore implements EventBackfillStateStore {

    private static final String BUCKET = "event-backfill";
    private static final String PROGRESS = "progress.json";
    private static final String CURSOR = "news-cursor.txt";

    private final ObjectStoragePort objects;

    @Inject
    public ObjectEventBackfillStateStore(ObjectStoragePort objects) {
        this.objects = objects;
    }

    @Override public EventBackfillPort.Progress load() {
        try {
            var bytes = objects.get(BUCKET, PROGRESS);
            if (bytes.isEmpty()) return null;
            var o = JsonUtils.parseObject(new String(bytes.get(), StandardCharsets.UTF_8));
            if (o == null) return null;
            return new EventBackfillPort.Progress(false,
                o.getString("phase") == null ? "idle" : o.getString("phase"),
                o.getInt("percent") == null ? 0 : o.getInt("percent"),
                o.getString("message") == null ? "" : o.getString("message")
                    + "（上次进程已结束，可再次触发续跑）",
                parse(o.getString("from")), parse(o.getString("to")),
                o.getInt("done") == null ? 0 : o.getInt("done"),
                o.getInt("total") == null ? 0 : o.getInt("total"),
                o.getString("updatedAt"));
        } catch (Exception e) {
            return null;
        }
    }

    @Override public void save(EventBackfillPort.Progress p) {
        try {
            var m = new LinkedHashMap<String, Object>();
            m.put("running", p.running());
            m.put("phase", p.phase());
            m.put("percent", p.percent());
            m.put("message", p.message());
            m.put("from", p.from() == null ? null : p.from().toString());
            m.put("to", p.to() == null ? null : p.to().toString());
            m.put("done", p.done());
            m.put("total", p.total());
            m.put("updatedAt", p.updatedAt());
            objects.put(BUCKET, PROGRESS,
                JsonUtils.toJson(m).getBytes(StandardCharsets.UTF_8), "application/json");
        } catch (java.io.IOException | RuntimeException e) {
            throw new IllegalStateException("保存事件回填进度失败: " + e.getMessage(), e);
        }
    }

    @Override public int readNewsCursor(int size) {
        try {
            var bytes = objects.get(BUCKET, CURSOR);
            if (bytes.isEmpty()) return 0;
            int value = Integer.parseInt(new String(bytes.get(), StandardCharsets.UTF_8).strip());
            return size <= 0 ? 0 : Math.floorMod(value, size);
        } catch (Exception e) {
            return 0;
        }
    }

    @Override public void writeNewsCursor(int cursor) {
        try {
            objects.put(BUCKET, CURSOR, Integer.toString(cursor).getBytes(StandardCharsets.UTF_8),
                "text/plain");
        } catch (java.io.IOException | RuntimeException e) {
            throw new IllegalStateException("保存新闻回填游标失败: " + e.getMessage(), e);
        }
    }

    private static LocalDate parse(String s) {
        if (s == null || s.isBlank()) return null;
        try { return LocalDate.parse(s); } catch (RuntimeException e) { return null; }
    }
}
