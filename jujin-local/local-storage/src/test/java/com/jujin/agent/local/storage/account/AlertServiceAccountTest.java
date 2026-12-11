package com.jujin.agent.local.storage.account;

import com.jujin.agent.account.model.Alert;
import com.jujin.agent.account.service.AlertService;

import com.jujin.agent.config.StoragePaths;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 预警的**账户隔离** —— 之前是单一全局 {@code store/alerts.json}，多账户下 A 设的预警会推给 B。
 */
class AlertServiceAccountTest {

    @Test
    void alertsArePerAccount(@TempDir Path home) {
        var svc = new AlertService(new FileAlertStore(home));
        svc.add("alice", "600519", "贵州茅台", new BigDecimal("1800"), "above");
        svc.add("bob", "000001", "平安银行", new BigDecimal("12"), "below");

        assertEquals(1, svc.list("alice").size());
        assertEquals("600519", svc.list("alice").get(0).code());
        assertEquals("000001", svc.list("bob").get(0).code());

        svc.remove("alice", "600519");
        assertTrue(svc.list("alice").isEmpty());
        assertEquals(1, svc.list("bob").size(), "删 alice 的预警不该动到 bob");
    }

    @Test
    void missingAccountFailsLoudly(@TempDir Path home) {
        var svc = new AlertService(new FileAlertStore(home));
        assertThrows(IllegalArgumentException.class, () -> svc.list(" "));
    }

    /** 迁移窗口已关闭：旧位置 store/alerts.json 不再自动搬进 local 账户。 */
    @Test
    void legacyGlobalFileIsNotMigratedAtRuntime(@TempDir Path home) throws Exception {
        Path legacy = home.resolve(StoragePaths.STORE_ALERTS);
        Files.createDirectories(legacy.getParent());
        Files.writeString(legacy, """
            {"v":1,"alerts":[{"code":"600519","name":"茅台","target":"1800",
             "direction":"above","triggered":false}]}
            """);

        var svc = new AlertService(new FileAlertStore(home));
        assertTrue(svc.list("local").isEmpty(), "旧预警不再自动归入 local 账户");
        assertTrue(Files.exists(legacy), "旧文件保留原处，等离线迁移");
    }

    @Test
    void multipleTriggeredAlertsKeepTheirPricesAndDoNotCorruptList(@TempDir Path home) {
        var svc = new AlertService(new FileAlertStore(home));
        svc.add("local", "600519", "贵州茅台", new BigDecimal("1800"), "above");
        svc.add("local", "000001", "平安银行", new BigDecimal("12"), "below");

        var fired = svc.check(code -> "600519".equals(code)
            ? new BigDecimal("1802.5") : new BigDecimal("11.8"));

        assertEquals(2, fired.size(), "两条同时命中不能因为 remove/add 抛 CME");
        assertEquals(new BigDecimal("1802.5"), fired.stream()
            .filter(f -> "600519".equals(f.alert().code())).findFirst().orElseThrow().price());
        assertTrue(svc.list("local").stream().allMatch(Alert::triggered));
        assertTrue(svc.check(code -> new BigDecimal("9999")).isEmpty(), "已触发的不再重复");
    }

}
