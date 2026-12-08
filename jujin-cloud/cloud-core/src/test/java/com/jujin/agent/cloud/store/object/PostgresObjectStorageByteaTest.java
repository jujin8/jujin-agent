package com.jujin.agent.cloud.store.object;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.db.Row;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class PostgresObjectStorageByteaTest {

    private CloudDatabase db;
    private PostgresObjectStorage storage;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        storage = new PostgresObjectStorage(db);
        db.db().execute("DELETE FROM cloud_object WHERE bucket = 'test-bytea'");
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DELETE FROM cloud_object WHERE bucket = 'test-bytea'");
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void storesRawBinaryAndColumnIsBytea() throws Exception {
        byte[] data = new byte[256];
        IntStream.range(0, 256).forEach(i -> data[i] = (byte) i);
        storage.put("test-bytea", "bin/blob", data, "application/octet-stream");
        assertArrayEquals(data, storage.get("test-bytea", "bin/blob").orElseThrow());

        var type = db.db().query("SELECT data_type FROM information_schema.columns "
                + "WHERE table_schema = current_schema() AND table_name = 'cloud_object' AND column_name = 'content'")
            .one(Row.class).orElseThrow().asString("data_type");
        assertEquals("bytea", type);
    }
}
