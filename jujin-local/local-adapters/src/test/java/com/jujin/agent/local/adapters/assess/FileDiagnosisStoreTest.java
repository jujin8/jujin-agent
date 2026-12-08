package com.jujin.agent.local.adapters.assess;

import com.jujin.agent.assess.core.DiagnosisResult;

import com.jujin.agent.storage.Market;
import com.jujin.agent.config.StoreFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 诊断历史/索引 JSONL 头行版本 — 新文件带头行、旧文件无头兼容、加载不受头行影响。
 */
class FileDiagnosisStoreTest {

    private static DiagnosisResult result(String code, String date, String style) {
        return new DiagnosisResult(
            code, "测试股", date, DiagnosisResult.Decision.BUY, BigDecimal.valueOf(80),
            "理由", List.of(), "", "", "", "", BigDecimal.valueOf(20), "", "", "", null, "[]", false, "") ;
    }

    private Path historyFile(FileDiagnosisStore store, Market market, String code) {
        return store.historyFile("local", market, code);
    }

    @Test
    void save_writesMetaHeaderOnce(@TempDir Path dir) throws Exception {
        var store = new FileDiagnosisStore(dir);
        store.save("local", result("600519", "2026-08-20", "value"), Market.CN, "value");

        Path hf = historyFile(store, Market.CN, "600519");
        var lines = Files.readAllLines(hf);
        assertEquals(2, lines.size()); // 头行 + 1 条记录
        assertTrue(StoreFormat.isMetaLine(lines.get(0)));
        assertEquals(Optional.of(1), StoreFormat.metaVersion(hf));

        // 二次保存（同日同指纹去重）不再追加，头行保持唯一
        store.save("local", result("600519", "2026-08-20", "value"), Market.CN, "value");
        assertEquals(2, Files.readAllLines(hf).size());
    }

    @Test
    void load_legacyFileWithoutHeader_compatible(@TempDir Path dir) throws Exception {
        var store = new FileDiagnosisStore(dir);
        Path hf = historyFile(store, Market.CN, "600519");
        Files.createDirectories(hf.getParent());
        // 旧格式：无头行
        Files.writeString(hf, "{\"code\":\"600519\",\"name\":\"x\",\"date\":\"2026-08-19\","
            + "\"decision\":\"HOLD\",\"confidence\":60,\"position\":0,\"reasoning\":\"r\","
            + "\"investStyle\":\"value\",\"timestamp\":\"2026-08-19T10:00:00Z\"}\n");

        var latest = store.loadLatest("local", "600519", Market.CN, "value");
        assertTrue(latest.isPresent());
        assertEquals("HOLD", latest.get().get("decision"));
        assertEquals("600519", latest.get().get("code"));
        assertEquals(Optional.empty(), StoreFormat.metaVersion(hf)); // 旧文件不补写
    }

    @Test
    void load_newFileWithHeader_skipsMeta(@TempDir Path dir) throws Exception {
        var store = new FileDiagnosisStore(dir);
        store.save("local", result("000001", "2026-08-19", "momentum"), Market.CN, "momentum");
        store.save("local", result("000001", "2026-08-20", "momentum"), Market.CN, "momentum");

        var recent = store.loadRecent("local", "000001", Market.CN, "momentum", 10);
        assertEquals(2, recent.size());
        assertEquals("2026-08-20", recent.get(0).get("date"));
        assertNull(recent.get(0).get("_meta")); // 头行不得混入结果
        assertNull(recent.get(1).get("_meta"));
    }
}
