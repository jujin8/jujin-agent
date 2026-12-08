package com.jujin.bff;

import com.jujin.bff.security.BffPassword;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class BffPasswordTest {

    @Test
    void hashIsSaltedAndVerifies() {
        var a = BffPassword.hash("secret");
        var b = BffPassword.hash("secret");
        assertNotEquals(a, b);
        assertTrue(BffPassword.matches("secret", a));
        assertFalse(BffPassword.matches("wrong", a));
        assertFalse(BffPassword.matches("secret", "bad-format"));
    }
}
