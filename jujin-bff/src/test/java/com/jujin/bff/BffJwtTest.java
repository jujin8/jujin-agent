package com.jujin.bff;

import com.jujin.bff.security.BffJwt;

import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

class BffJwtTest {

    private static final String SECRET = "s".repeat(32);

    @Test
    void mintsAndVerifiesClaims() {
        var token = BffJwt.mint(SECRET, "issuer", "audience", "u1", "a1", "r1",
            Instant.now(), 60);
        var claims = BffJwt.verify(token, SECRET, "issuer", "audience");
        assertEquals("u1", claims.userId());
        assertEquals("a1", claims.accountId());
        assertEquals("r1", claims.requestId());
    }

    @Test
    void rejectsTamperedExpiredAndWrongAudience() {
        var now = Instant.now();
        var token = BffJwt.mint(SECRET, "issuer", "audience", "u1", "a1", "r1", now, 60);
        assertThrows(BffJwt.InvalidToken.class,
            () -> BffJwt.verify(token.replace(".", "x."), SECRET, "issuer", "audience"));
        assertThrows(BffJwt.InvalidToken.class,
            () -> BffJwt.verify(token, SECRET, "issuer", "other"));

        var expired = BffJwt.mint(SECRET, "issuer", "audience", "u1", "a1", "r1",
            now.minusSeconds(120), 60);
        assertThrows(BffJwt.InvalidToken.class,
            () -> BffJwt.verify(expired, SECRET, "issuer", "audience"));
    }
}
