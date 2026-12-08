package com.jujin.agent.cloud.store.object;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * 真实 S3/MinIO/OSS S3 兼容端点联调。
 *
 * <p>未配置 jujin.s3.test.endpoint 时整类跳过，CI 不访问外网。
 * 配置后只操作唯一 key-prefix，并在结束时清理。
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class S3ObjectStorageIntegrationTest {

    private static S3ObjectStorage storage;
    private static String testPrefix;

    @BeforeAll
    static void setUp() {
        String endpoint = System.getProperty("jujin.s3.test.endpoint", "").strip();
        assumeTrue(!endpoint.isEmpty(),
            "未配置 jujin.s3.test.endpoint，跳过真实 S3/MinIO 集成测试");
        String region = System.getProperty("jujin.s3.test.region", "us-east-1");
        String bucket = System.getProperty("jujin.s3.test.bucket", "").strip();
        String access = System.getProperty("jujin.s3.test.access-key", "").strip();
        String secret = System.getProperty("jujin.s3.test.secret-key", "").strip();
        String token = System.getProperty("jujin.s3.test.session-token", "");
        boolean pathStyle = !"false".equalsIgnoreCase(
            System.getProperty("jujin.s3.test.path-style", "true"));
        assumeTrue(!bucket.isEmpty(), "jujin.s3.test.bucket 未配置");
        assumeTrue(!access.isEmpty() && !secret.isEmpty(),
            "jujin.s3.test.access-key/secret-key 未配置");
        testPrefix = "jujin-it-" + UUID.randomUUID();
        storage = new S3ObjectStorage(endpoint, region, bucket, access, secret, token,
            pathStyle, testPrefix);
    }

    @AfterAll
    static void tearDown() throws Exception {
        if (storage == null) return;
        for (var info : storage.list("it", "")) {
            storage.delete("it", info.key());
        }
    }

    @Test
    @Order(1)
    void binaryPutGetStreamListDelete() throws Exception {
        byte[] data = new byte[512];
        for (int i = 0; i < data.length; i++) data[i] = (byte) (i * 31);
        storage.put("it", "binary/data.bin", data, "application/octet-stream");
        assertArrayEquals(data, storage.get("it", "binary/data.bin").orElseThrow());
        try (var in = storage.getStream("it", "binary/data.bin").orElseThrow()) {
            assertArrayEquals(data, in.readAllBytes());
        }
        var list = storage.list("it", "binary/");
        assertEquals(1, list.size());
        assertEquals("binary/data.bin", list.get(0).key());
        assertEquals(data.length, list.get(0).size());
        storage.delete("it", "binary/data.bin");
        assertTrue(storage.get("it", "binary/data.bin").isEmpty());
    }

    @Test
    @Order(2)
    void utf8KeysAndPrefixListWork() throws Exception {
        storage.put("it", "中文/报告.md", "内容".getBytes(StandardCharsets.UTF_8),
            "text/markdown; charset=utf-8");
        try (var in = storage.getStream("it", "中文/报告.md").orElseThrow()) {
            assertEquals("内容", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        assertEquals(1, storage.list("it", "中文/").size());
        storage.delete("it", "中文/报告.md");
    }
}
