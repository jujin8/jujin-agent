package com.jujin.bff.billing;

import com.jujin.bff.security.BffJwt;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;

/** 向 Cloud 拉取已落盘 turn_bill；BFF 只读，不重新计算金额。 */
public final class BffBillingClient {

    public record CloudBill(int status, String body) {}

    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .build();
    private final String cloudBase;
    private final String agentSecret;
    private final String agentIssuer;
    private final String agentAudience;

    public BffBillingClient(String cloudBase, String agentSecret, String agentIssuer,
                     String agentAudience) {
        this.cloudBase = cloudBase;
        this.agentSecret = agentSecret;
        this.agentIssuer = agentIssuer;
        this.agentAudience = agentAudience;
    }

    public CloudBill fetch(String userId, String accountId, String sessionId, String turnId) {
        String token = BffJwt.mint(agentSecret, agentIssuer, agentAudience, userId, accountId,
            "reconcile-" + UUID.randomUUID(), Instant.now(), 60);
        String url = cloudBase + "/internal/v1/billing/turns/"
            + java.net.URLEncoder.encode(sessionId, java.nio.charset.StandardCharsets.UTF_8)
            + "/" + java.net.URLEncoder.encode(turnId, java.nio.charset.StandardCharsets.UTF_8);
        var request = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer " + token)
            .GET().build();
        try {
            var response = http.send(request, HttpResponse.BodyHandlers.ofString());
            return new CloudBill(response.statusCode(), response.body());
        } catch (IOException e) {
            return new CloudBill(0, "");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new CloudBill(0, "");
        }
    }
}
