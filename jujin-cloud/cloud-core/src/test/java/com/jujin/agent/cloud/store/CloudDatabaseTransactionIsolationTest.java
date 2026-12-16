package com.jujin.agent.cloud.store;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@Tag("postgres")
class CloudDatabaseTransactionIsolationTest {

    @AfterEach
    void clear() {
        PostgresTestSupport.clear();
    }

    /**
     * Freeway 的 Database.transaction 在共享实例上事务期间会拒绝其他线程查询；
     * CloudDatabase 必须把事务隔离到独立连接，不能阻塞/打断并发 HTTP/runner 请求。
     */
    @Test
    void transactionOnOneThreadDoesNotBreakConcurrentQueriesOnAnother() throws Exception {
        PostgresTestSupport.configure();
        try (var database = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
                SymbolProvider.systemProperties()))) {
            var inTx = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var error = new AtomicReference<Throwable>();
            var worker = Thread.ofPlatform().start(() -> {
                try {
                    database.db().transaction(() -> {
                        database.db().query("SELECT 1 AS n").one(Row.class).orElseThrow();
                        inTx.countDown();
                        try {
                            if (!release.await(10, TimeUnit.SECONDS)) {
                                throw new IllegalStateException("测试事务等待超时");
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                    });
                } catch (Throwable t) {
                    error.set(t);
                    inTx.countDown();
                }
            });
            assertTrue(inTx.await(10, TimeUnit.SECONDS), "事务线程未启动");
            try {
                assertNull(error.get(), "事务开始失败: " + error.get());
                int n = database.db().query("SELECT 1 AS n")
                    .one(Row.class).orElseThrow().asInt("n");
                assertEquals(1, n, "事务进行中其他线程查询不得被 foreign transaction 守卫拒绝");
            } finally {
                release.countDown();
                worker.join(10_000);
            }
            assertNull(error.get(), "事务线程失败: " + error.get());
        }
    }
}
