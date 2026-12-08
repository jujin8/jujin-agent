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

    /** 旧位置 store/alerts.json 在启动时搬进 local 账户。 */
    @Test
    void legacyGlobalFileMovesIntoLocalAccount(@TempDir Path home) throws Exception {
        Path legacy = home.resolve(StoragePaths.STORE_ALERTS);
        Files.createDirectories(legacy.getParent());
        Files.writeString(legacy, """
            {"v":1,"alerts":[{"code":"600519","name":"茅台","target":"1800",
             "direction":"above","triggered":false}]}
            """);

        var svc = new AlertService(new FileAlertStore(home));
        assertEquals(1, svc.list("local").size(), "旧预警应归入 local 账户");
        assertFalse(Files.exists(legacy), "迁移后旧文件不应留在原处");
    }

    /** 目标账户已有预警文件时不迁移 —— 不覆盖。 */
    @Test
    void existingAccountFileIsNotOverwritten(@TempDir Path home) throws Exception {
        Path legacy = home.resolve(StoragePaths.STORE_ALERTS);
        Files.createDirectories(legacy.getParent());
        Files.writeString(legacy, """
            {"v":1,"alerts":[{"code":"600519","name":"旧","target":"1",
             "direction":"above","triggered":false}]}
            """);
        var first = new AlertService(new FileAlertStore(home));
        // 先让 local 自己写一份（模拟已有账户数据）
        Path target = home.resolve(StoragePaths.accountAlerts("local"));
        Files.deleteIfExists(target);
        first.add("local", "000001", "新", new BigDecimal("12"), "below");

        // 再放一份旧文件、重新构造：目标已存在 → 不迁
        Files.writeString(legacy, """
            {"v":1,"alerts":[{"code":"600519","name":"旧","target":"1",
             "direction":"above","triggered":false}]}
            """);
        var second = new AlertService(new FileAlertStore(home));
        assertEquals(1, second.list("local").size());
        assertEquals("000001", second.list("local").get(0).code(), "已有账户数据优先");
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
