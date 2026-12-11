package com.jujin.bff.http;

import java.util.List;

/** Contract inventory for the BFF's documented external surface. */
public final class BffRoutes {

    public record Entry(String method, String path) {}

    public static final List<Entry> DOCUMENTED = List.of(
        new Entry("GET", "/healthz"),
        new Entry("GET", "/meta"),
        new Entry("GET", "/readyz"),
        new Entry("POST", "/bff/v1/auth/login"),
        new Entry("POST", "/bff/v1/auth/refresh"),
        new Entry("POST", "/bff/v1/auth/logout"),
        new Entry("GET", "/bff/v1/auth/me"),
        new Entry("POST", "/bff/v1/payments/callback"),
        new Entry("POST", "/bff/v1/payments/refund/callback/{provider}"),
        new Entry("POST", "/bff/v1/payments/callback/{provider}"),
        new Entry("GET", "/bff/v1/wallet"),
        new Entry("GET", "/bff/v1/wallet/transactions"),
        new Entry("GET", "/bff/v1/wallet/topups"),
        new Entry("POST", "/bff/v1/wallet/topups"),
        new Entry("GET", "/bff/v1/bills"),
        new Entry("POST", "/bff/v1/bills/{billId}/refund"),
        new Entry("POST", "/bff/v1/wallet/topups/{topupId}/refund"),
        new Entry("POST", "/bff/v1/billing/reconcile"),
        new Entry("POST", "/bff/v1/chat/stream"),
        new Entry("GET", "/bff/v1/sessions/{id}/events"),
        new Entry("GET", "/bff/v1/billing/turns/{sessionId}/{turnId}")
    );

    private BffRoutes() {}
}
