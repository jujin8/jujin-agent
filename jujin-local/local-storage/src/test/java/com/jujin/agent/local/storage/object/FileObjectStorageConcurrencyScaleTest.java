package com.jujin.agent.local.storage.object;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 可配置对象数/对象大小/并发度的文件对象存储压测；默认跳过。 */
class FileObjectStorageConcurrencyScaleTest {

    @TempDir
    Path root;

    @Test
    void concurrentObjectsRemainAuditable() throws Exception {
        int objects = Integer.getInteger("jujin.scale.object.objects", 0);
        int sizeKb = Integer.getInteger("jujin.scale.object.size.kb", 64);
        int threads = Integer.getInteger("jujin.scale.object.threads", 8);
        assumeTrue(objects > 0, "设置 -Djujin.scale.object.objects=N 才运行对象存储压测");
        assertTrue(sizeKb > 0);
        assertTrue(threads > 0);
        byte[] data = new byte[sizeKb * 1024];
        for (int i = 0; i < data.length; i++) data[i] = (byte) (i * 17);

        var store = FileObjectStorage.at(root);
        var ready = new CountDownLatch(threads);
        var start = new CountDownLatch(1);
        var futures = new ArrayList<java.util.concurrent.Future<?>>();
        long started = System.nanoTime();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            for (int t = 0; t < threads; t++) {
                int worker = t;
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await();
                    for (int i = worker; i < objects; i += threads) {
                        store.put("accounts", "scale/obj-" + i + ".bin", data,
                            "application/octet-stream");
                    }
                    return null;
                }));
            }
            ready.await();
            start.countDown();
            for (var f : futures) f.get();
        }
        long elapsedMs = Math.max(1, (System.nanoTime() - started) / 1_000_000);
        var audit = store.audit();
        assertEquals(objects, audit.objects());
        assertEquals((long) objects * data.length, audit.bytes());
        assertTrue(audit.healthy());
        System.out.printf("SCALE object storage: objects=%d sizeKb=%d threads=%d "
                + "elapsedMs=%d mbPerSec=%.1f%n",
            objects, sizeKb, threads, elapsedMs,
            objects * (double) sizeKb / 1024.0 * 1000.0 / elapsedMs);
    }
}
