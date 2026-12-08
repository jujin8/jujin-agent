package com.jujin.agent.http.support;

import com.jujin.agent.local.storage.account.AccountStore;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.storage.Market;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Handler 取账户的唯一入口：只认 RequestContext，缺失/未知账户都明确失败。
 *
 * <p>这里锁住的是三件容易退化的事：不回退 local、不依赖 AccountStore.current()、
 * 不接受客户端传别的账户。
 */
class RequestAccountsTest {

    private static RequestAccounts resolver(Path dir) {
        return new RequestAccounts(new AccountStore(dir));
    }

    @Test
    void resolvesAccountFromRequestContext(@TempDir Path dir) throws Exception {
        var accounts = new AccountStore(dir);
        accounts.create("family", "家庭", Market.CN);
        var resolver = new RequestAccounts(accounts);

        var ctx = RequestContext.call(new RequestAccount("u1", "family", null, java.util.Set.of()),
            resolver::require);

        assertEquals("family", ctx.accountId());
        assertEquals("家庭", ctx.accountName());
    }

    @Test
    void missingContextFailsClosed(@TempDir Path dir) {
        var resolver = resolver(dir);

        var ex = assertThrows(IllegalStateException.class, resolver::id);
        assertTrue(ex.getMessage().contains("RequestContext"), ex.getMessage());
    }

    /** 上下文里的账户在账户表里不存在时，不能悄悄回落到 local。 */
    @Test
    void unknownAccountIsRejectedWithoutFallback(@TempDir Path dir) {
        var resolver = resolver(dir);

        var ex = assertThrows(ApiException.class, () -> RequestContext.call(
            RequestAccount.local("no-such-account"), resolver::require));

        assertEquals(403, ex.status());
        assertTrue(ex.getMessage().contains("no-such-account"), ex.getMessage());
    }

    /** 显式传当前账户可以（兼容回显）；传别的账户是 400，不是静默读别人。 */
    @Test
    void foreignAccountParameterIsRejected(@TempDir Path dir) {
        var resolver = resolver(dir);

        RequestContext.run(RequestAccount.local("local"), () -> {
            assertDoesNotThrow(() -> resolver.requireSame("local", "account"));
            var ex = assertThrows(ApiException.class,
                () -> resolver.requireSame("family", "account"));
            assertEquals(400, ex.status());
            assertTrue(ex.getMessage().contains("account"), ex.getMessage());
        });
    }
}
