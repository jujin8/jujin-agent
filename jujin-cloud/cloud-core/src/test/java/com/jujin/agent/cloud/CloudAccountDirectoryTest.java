package com.jujin.agent.cloud;

import com.jujin.agent.cloud.adapter.auth.CloudAccountDirectory;


import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** cloud 账户目录只认当前请求账户，跨账户查询必须为空。 */
class CloudAccountDirectoryTest {

    private static final CloudAccountDirectory DIR = new CloudAccountDirectory("CN");

    @Test
    void onlyCurrentRequestAccountIsResolvable() {
        var current = new RequestAccount("user_1", "acc_1", "req_1", java.util.Set.of("chat"));
        var found = RequestContext.call(current, () -> DIR.find("acc_1"));
        assertTrue(found.isPresent());
        assertEquals("acc_1", found.orElseThrow().accountId());
        assertEquals("user_1", found.orElseThrow().operatorId());

        assertTrue(RequestContext.call(current, () -> DIR.find("acc_2")).isEmpty(),
            "不能通过 accountId 查别的租户");
        assertEquals(1, RequestContext.call(current, DIR::list).size());
    }

    @Test
    void outsideRequestNoAccountIsReturned() {
        assertTrue(DIR.find("acc_1").isEmpty());
        assertTrue(DIR.list().isEmpty());
    }
}
