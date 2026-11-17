package com.jujin.agent.assess.core;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 角色注册同样要走命名校验，避免新增分析师时混入驼峰或无名空间的名字。 */
class AnalystRoleNamingTest {

    @Test
    void allRegisteredAnalystRolesAreValid() {
        for (var entry : AnalystRegistry.ALL) {
            assertDoesNotThrow(() -> AnalystRegistry.validateRole(entry.role()),
                "角色不合规: " + entry.role());
        }
    }

    @Test
    void rejectsCamelCaseRole() {
        assertThrows(IllegalArgumentException.class,
            () -> AnalystRegistry.validateRole("analystFundamentals"));
    }

    @Test
    void rejectsRoleWithoutCategoryPrefix() {
        assertThrows(IllegalArgumentException.class,
            () -> AnalystRegistry.validateRole("market"));
    }

    @Test
    void rejectsLegacyRolePrefixForNewRecords() {
        assertThrows(IllegalArgumentException.class,
            () -> AnalystRegistry.validateRole("role_market"));
    }

    @Test
    void acceptsCategoryPrefixedRole() {
        assertDoesNotThrow(() -> AnalystRegistry.validateRole("analyst_technical"));
    }
}
