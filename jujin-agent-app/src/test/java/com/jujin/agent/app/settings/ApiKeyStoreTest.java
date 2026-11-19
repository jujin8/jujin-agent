package com.jujin.agent.app.settings;

import com.jujin.freeway.commons.json.JsonUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 密钥读写的三条硬约束：**不回传明文、来源按优先级、只改白名单键**。
 */
class ApiKeyStoreTest {

    @TempDir
    Path homeDir;

    private Path config() { return homeDir.resolve("config.json"); }

    private ApiKeyStore store(Map<String, String> sysprops, Map<String, String> env) {
        return new ApiKeyStore(config(), sysprops::get, env::get, k -> null);
    }

    @Test
    void reportsSourceAndNeverReturnsPlaintext() throws Exception {
        Files.writeString(config(), """
            {"LLM_API_KEY":"sk-1234567890abcd","OTHER":"keep-me"}
            """);
        var store = store(Map.of(), Map.of());

        var llm = store.status().fields().stream()
            .filter(f -> f.key().equals("LLM_API_KEY")).findFirst().orElseThrow();

        assertTrue(llm.configured());
        assertEquals("config.json", llm.source());
        assertEquals("sk-1…abcd", llm.masked());
        assertFalse(llm.masked().contains("1234567890"), "掩码不能泄露中间段");
        assertFalse(store.status().toString().contains("sk-1234567890abcd"),
            "状态对象里不允许出现完整密钥");
    }

    @Test
    void syspropAndEnvWinOverFileInReportedSource() throws Exception {
        Files.writeString(config(), """
            {"WEBSEARCH_API_KEY":"file-key-12345678"}
            """);

        var fromEnv = store(Map.of(), Map.of("WEBSEARCH_API_KEY", "env-key-12345678"))
            .status().fields().stream().filter(f -> f.key().equals("WEBSEARCH_API_KEY"))
            .findFirst().orElseThrow();
        assertEquals("环境变量", fromEnv.source());

        var fromSys = store(Map.of("WEBSEARCH_API_KEY", "sys-key-12345678"), Map.of())
            .status().fields().stream().filter(f -> f.key().equals("WEBSEARCH_API_KEY"))
            .findFirst().orElseThrow();
        assertEquals("系统属性（-D）", fromSys.source());
    }

    @Test
    void saveOnlyTouchesWhitelistedKeysAndPreservesTheRest() throws Exception {
        Files.writeString(config(), """
            {"LLM_API_KEY":"old","OTHER":"keep-me","diagnosis":{"debateRounds":3}}
            """);
        var store = store(Map.of(), Map.of());

        store.save(Map.of("WEBSEARCH_API_KEY", "search-key-123456"), List.of("LLM_API_KEY"));

        var json = JsonUtils.parseObject(Files.readString(config())).toMap();
        assertEquals("search-key-123456", json.get("WEBSEARCH_API_KEY"));
        assertEquals("keep-me", json.get("OTHER"));
        assertTrue(json.containsKey("diagnosis"), "嵌套配置必须保留");
        assertFalse(json.containsKey("LLM_API_KEY"), "clear 必须删掉该键");
    }

    @Test
    void blankValueMeansKeepAndUnknownKeyIsRejected() {
        var store = store(Map.of(), Map.of());
        var before = store.status();

        var after = store.save(Map.of("LLM_API_KEY", "   "), List.of());
        assertFalse(after.fields().stream().anyMatch(f -> f.key().equals("LLM_API_KEY")
            && f.configured()), "空串不能写入");

        assertThrows(IllegalArgumentException.class,
            () -> store.save(Map.of("freedom.http.server.port", "9999"), List.of()));
        assertThrows(IllegalArgumentException.class,
            () -> store.save(Map.of(), List.of("SOME_OTHER_KEY")));
        assertEquals(before.fields().size(), after.fields().size());
    }

    @Test
    void corruptConfigIsNeverOverwritten() throws Exception {
        Files.writeString(config(), "{not json");
        var store = store(Map.of(), Map.of());

        assertThrows(IllegalStateException.class,
            () -> store.save(Map.of("LLM_API_KEY", "new-key-123456"), List.of()));
        assertEquals("{not json", Files.readString(config()), "解析失败时不能落盘");
    }

    @Test
    void maskIsSafeForShortOrMissingValues() {
        assertEquals("", ApiKeyStore.mask(null));
        assertEquals("已设置", ApiKeyStore.mask("short"));
        assertEquals("abcd…wxyz", ApiKeyStore.mask("abcdefghijklmnopwxyz"));
    }
}
