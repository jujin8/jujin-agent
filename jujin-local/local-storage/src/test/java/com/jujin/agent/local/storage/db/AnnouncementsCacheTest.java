package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.model.Announcement;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import com.jujin.freeway.ioc.symbol.SymbolSpec;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AnnouncementsCacheTest {

    @Test
    void storesAnnouncementDateNotFetchDate(@TempDir Path dir) {
        var dbs = new PublicDatabases(symbols(), dir);
        dbs.bootstrapAll();
        var cache = new AnnouncementsCache(new PayloadStore(dbs));
        LocalDate published = LocalDate.of(2026, 6, 3);
        LocalDate fetched = LocalDate.of(2026, 11, 25);
        cache.append("600519", List.of(new Announcement("a1", "600519", "贵州茅台",
            "关于调整分红金额的公告", "利润分配", published, "https://example/pdf")), fetched);

        var june = cache.recent("600519", LocalDate.of(2026, 6, 1), LocalDate.of(2026, 6, 30));
        assertEquals(1, june.size());
        assertEquals(published, june.get(0).date());
        assertTrue(cache.recent("600519", LocalDate.of(2026, 11, 1),
            LocalDate.of(2026, 11, 30)).isEmpty(), "不能再把 6 月公告记到 11 月");

        var cov = new PayloadStore(dbs).coverage("announcements");
        assertEquals(1, cov.rows());
        assertEquals(1, cov.codes());
        assertEquals(published, cov.minDate());
        assertEquals(published, cov.maxDate());
    }

    private static SymbolSource symbols() {
        return new SymbolSource() {
            @Override public String resolve(String key) { return null; }
            @Override public String resolve(String key, String def) { return def; }
            @Override public <T> T resolve(SymbolSpec<T> spec) { return spec.defaultValue(); }
            @Override public String expand(String input) { return input; }
        };
    }
}
