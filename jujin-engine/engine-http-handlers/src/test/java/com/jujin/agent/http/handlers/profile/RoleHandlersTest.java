package com.jujin.agent.http.handlers.profile;

import com.jujin.agent.http.dto.CatalogViews;
import com.jujin.agent.http.handlers.HttpExchangeStub;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class RoleHandlersTest {

    @Test
    void listRolesReturnsStableCatalogView() throws Exception {
        var ex = HttpExchangeStub.get();

        new RoleHandlers.ListRoles().handle(ex.exchange());

        assertEquals(200, ex.status());
        var body = assertInstanceOf(CatalogViews.RoleList.class, ex.json());
        assertFalse(body.roles().isEmpty(), "角色目录不能为空");
        assertEquals(body.roles().size(), body.count());
        assertTrue(body.roles().stream().allMatch(r -> r.id() != null && r.label() != null));
    }
}
