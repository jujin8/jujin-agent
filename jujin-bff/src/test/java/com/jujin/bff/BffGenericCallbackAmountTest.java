package com.jujin.bff;

import com.jujin.bff.http.BffApplication;
import com.jujin.bff.model.BffTopup;
import com.jujin.bff.security.BffSignature;
import com.jujin.bff.storage.postgres.BffPostgresTopupStore;
import com.jujin.bff.storage.postgres.BffPostgresWalletStore;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.*;

/** generic 支付回调带金额时必须比对；不一致不入账（审计 A1）。 */
class BffGenericCallbackAmountTest {

    private static final String USER_SECRET = "u".repeat(32);
    private static final String AGENT_SECRET = "a".repeat(32);
    private static final String CALLBACK_SECRET = "p".repeat(32);

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    private BffApplication.Config config() {
        return new BffApplication.Config("http://127.0.0.1:1", USER_SECRET,
            "jujin-users", "jujin-bff", AGENT_SECRET, "jujin-bff", "jujin-agent",
            120, Duration.ofSeconds(5), 900, 3600, 120,
            CALLBACK_SECRET, "", 0, 300, 24, new BigDecimal("10.00"), "", "",
            BffTestPg.url(), BffTestPg.user(), BffTestPg.password(), 0);
    }

    private static HttpResponse<String> callback(int port, String body) throws Exception {
        long ts = Instant.now().getEpochSecond();
        String signature = BffSignature.sign(CALLBACK_SECRET, String.valueOf(ts), body);
        return HttpClient.newHttpClient().send(
            HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                    + "/bff/v1/payments/callback"))
                .timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json")
                .header("X-BFF-Payment-Timestamp", String.valueOf(ts))
                .header("X-BFF-Payment-Signature", signature)
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build(),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void mismatchedAmountIsRejectedAndNothingIsCredited() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var topup = topups.create("acct-amount", new BigDecimal("5.00"), "CNY", "generic-amount");

        var bff = BffApplication.start(0, config());
        try {
            int port = bff.getAddress().getPort();
            var rejected = callback(port,
                "{\"topupId\":\"" + topup.id() + "\",\"status\":\"PAID\","
                    + "\"providerRef\":\"pay-1\",\"amount\":\"50.00\"}");
            assertEquals(400, rejected.statusCode(), rejected.body());
            assertTrue(rejected.body().contains("PAYMENT_AMOUNT_MISMATCH"), rejected.body());
            assertEquals(BffTopup.Status.PENDING,
                topups.find(topup.id()).orElseThrow().status());
            assertEquals(0, BigDecimal.ZERO.compareTo(wallets.wallet("acct-amount").balance()));

            var accepted = callback(port,
                "{\"topupId\":\"" + topup.id() + "\",\"status\":\"PAID\","
                    + "\"providerRef\":\"pay-1\",\"amount\":\"5.00\"}");
            assertEquals(200, accepted.statusCode(), accepted.body());
            assertEquals(BffTopup.Status.PAID, topups.find(topup.id()).orElseThrow().status());
            assertEquals(0, new BigDecimal("5.00").compareTo(
                wallets.wallet("acct-amount").balance()));
        } finally {
            bff.stop(0);
        }
    }

    @Test
    void missingAmountIsRejectedAndNothingIsCredited() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var wallets = new BffPostgresWalletStore(pg);
        var topup = topups.create("acct-no-amount", new BigDecimal("5.00"), "CNY",
            "generic-no-amount");

        var bff = BffApplication.start(0, config());
        try {
            int port = bff.getAddress().getPort();
            var rejected = callback(port,
                "{\"topupId\":\"" + topup.id() + "\",\"status\":\"PAID\","
                    + "\"providerRef\":\"pay-1\"}");
            assertEquals(400, rejected.statusCode(), rejected.body());
            assertTrue(rejected.body().contains("amount"), rejected.body());
            assertEquals(BffTopup.Status.PENDING,
                topups.find(topup.id()).orElseThrow().status());
            assertEquals(0, BigDecimal.ZERO.compareTo(
                wallets.wallet("acct-no-amount").balance()));
        } finally {
            bff.stop(0);
        }
    }
}
