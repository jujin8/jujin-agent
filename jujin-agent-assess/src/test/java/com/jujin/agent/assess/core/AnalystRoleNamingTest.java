package com.jujin.agent.assess.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 角色注册同样要走命名校验，避免新增分析师时混入驼峰或无名空间的名字。 */
class AnalystRoleNamingTest {

    @Test
    void allRegisteredAnalystRolesAreValid() {
        for (var entry : RoleCatalog.STANDARD.analysts()) {
            assertDoesNotThrow(() -> RoleCatalog.STANDARD.validateAnalystRole(entry.id()),
                "角色不合规: " + entry.id());
        }
    }

    @Test
    void rejectsCamelCaseRole() {
        assertThrows(IllegalArgumentException.class,
            () -> RoleCatalog.STANDARD.validateAnalystRole("analystFundamentals"));
    }

    @Test
    void rejectsRoleWithoutCategoryPrefix() {
        assertThrows(IllegalArgumentException.class,
            () -> RoleCatalog.STANDARD.validateAnalystRole("market"));
    }

    @Test
    void rejectsLegacyRolePrefixForNewRecords() {
        assertThrows(IllegalArgumentException.class,
            () -> RoleCatalog.STANDARD.validateAnalystRole("role_market"));
    }

    @Test
    void acceptsCategoryPrefixedRole() {
        assertDoesNotThrow(() -> RoleCatalog.STANDARD.validateAnalystRole("analyst_technical"));
    }
}
