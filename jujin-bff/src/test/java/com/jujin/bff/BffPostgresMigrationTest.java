package com.jujin.bff;

import com.jujin.bff.storage.postgres.BffPostgres;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BffPostgresMigrationTest {

    @Test
    void splitsStatementsAndIgnoresSemicolonsInQuotesAndComments() throws Exception {
        String[] statements = BffPostgres.splitStatements("""
            -- comment; not a separator
            CREATE TABLE a (id TEXT);
            INSERT INTO a VALUES ('x;y');
            /* block; comment */
            CREATE TABLE b (
              id TEXT
            );
            """);
        assertEquals(3, statements.length);
        assertTrue(statements[0].contains("CREATE TABLE a"));
        assertTrue(statements[1].contains("x;y"));
        assertTrue(statements[2].contains("CREATE TABLE b"));
    }

    @Test
    void rejectsUnclosedQuote() {
        assertThrows(java.io.IOException.class,
            () -> BffPostgres.splitStatements("SELECT 'unclosed"));
    }
}
