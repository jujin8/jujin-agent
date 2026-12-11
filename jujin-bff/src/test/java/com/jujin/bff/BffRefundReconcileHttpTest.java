package com.jujin.bff;

import com.jujin.bff.http.BffApplication;
import com.jujin.bff.model.BffTopup;
import com.jujin.bff.storage.postgres.BffPostgresTopupStore;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class BffRefundReconcileHttpTest {

    private static final String RECONCILE_SECRET = "r".repeat(32);

    @BeforeEach
    void pg() throws Exception {
        BffTestPg.assume();
        BffTestPg.clean();
    }

    private BffApplication.Config config() {
        return new BffApplication.Config("http://127.0.0.1:1", "u".repeat(32),
            "jujin-users", "jujin-bff", "a".repeat(32), "jujin-bff", "jujin-agent",
            120, Duration.ofSeconds(5), 900, 3600, 120,
            "", "", 0, 300, 24, new BigDecimal("10.00"), "",
            RECONCILE_SECRET,
            BffTestPg.url(), BffTestPg.user(), BffTestPg.password(), 0);
    }

    private static HttpResponse<String> post(int port, String body, String secret)
            throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(
                "http://127.0.0.1:" + port + "/bff/v1/payments/refunds/reconcile"))
            .timeout(Duration.ofSeconds(5))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(body));
        if (secret != null) builder.header("X-BFF-Refund-Reconcile-Secret", secret);
        return HttpClient.newHttpClient().send(builder.build(),
            HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void secretProtectsManualReconcileAndCanApplyVerifiedStatus() throws Exception {
        var pg = BffTestPg.pg();
        var topups = new BffPostgresTopupStore(pg);
        var topup = topups.create("acct-manual", new BigDecimal("5.00"), "CNY",
            "manual-http", "generic", null);
        topups.markPaid(topup.id(), "pay-1");
        topups.beginRefund(topup.id(), "refund_manual_http");

        var bff = BffApplication.start(0, config());
        try {
            int port = bff.getAddress().getPort();
            var body = "{\"topupId\":\"" + topup.id() + "\",\"status\":\"SUCCESS\"}";
            assertEquals(401, post(port, body, null).statusCode());
            assertEquals(401, post(port, body, "wrong-secret").statusCode());

            var ok = post(port, body, RECONCILE_SECRET);
            assertEquals(200, ok.statusCode(), ok.body());
            assertTrue(ok.body().contains("\"status\":\"REFUNDED\""), ok.body());
            assertEquals(BffTopup.Status.REFUNDED,
                topups.find(topup.id()).orElseThrow().status());
        } finally {
            bff.stop(0);
        }
    }

    @Test
    void missingTopupReturns404AfterSecretCheck() throws Exception {
        var bff = BffApplication.start(0, config());
        try {
            var response = post(bff.getAddress().getPort(),
                "{\"topupId\":\"missing\"}", RECONCILE_SECRET);
            assertEquals(404, response.statusCode(), response.body());
            assertTrue(response.body().contains("TOPUP_NOT_FOUND"), response.body());
        } finally {
            bff.stop(0);
        }
    }
}
