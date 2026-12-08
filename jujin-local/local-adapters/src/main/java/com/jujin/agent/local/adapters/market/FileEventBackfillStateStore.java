package com.jujin.agent.local.adapters.market;

import com.jujin.agent.config.AtomicFile;
import com.jujin.agent.market.collect.EventBackfillStateStore;
import com.jujin.agent.market.port.EventBackfillPort;
import com.jujin.freeway.commons.json.JsonObject;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.ioc.annotation.Inject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.LinkedHashMap;

/** Local checkpoint files under outputs/. */
public final class FileEventBackfillStateStore implements EventBackfillStateStore {

    private final Path progressFile;
    private final Path newsCursorFile;

    @Inject
    public FileEventBackfillStateStore(@Inject("homeDir") Path homeDir) {
        this.progressFile = homeDir.resolve("outputs/event-backfill.json");
        this.newsCursorFile = homeDir.resolve("outputs/event-backfill-news-cursor.txt");
    }

    @Override public EventBackfillPort.Progress load() {
        if (!Files.exists(progressFile)) return null;
        try {
            JsonObject o = JsonUtils.parseObject(Files.readString(progressFile));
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
            return new EventBackfillPort.Progress(false, "idle", 0, "进度文件无法解析",
                null, null, 0, 0, null);
        }
    }

    @Override public void save(EventBackfillPort.Progress p) {
        try {
            Files.createDirectories(progressFile.getParent());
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
            AtomicFile.writeString(progressFile, JsonUtils.toJson(m));
        } catch (Exception ignored) {
        }
    }

    @Override public int readNewsCursor(int size) {
        try {
            if (!Files.exists(newsCursorFile)) return 0;
            int value = Integer.parseInt(Files.readString(newsCursorFile).strip());
            return size <= 0 ? 0 : Math.floorMod(value, size);
        } catch (Exception e) {
            return 0;
        }
    }

    @Override public void writeNewsCursor(int cursor) {
        try {
            Files.createDirectories(newsCursorFile.getParent());
            AtomicFile.writeString(newsCursorFile, Integer.toString(cursor));
        } catch (Exception ignored) {
        }
    }

    private static LocalDate parse(String s) {
        if (s == null || s.isBlank()) return null;
        try { return LocalDate.parse(s); } catch (RuntimeException e) { return null; }
    }
}
