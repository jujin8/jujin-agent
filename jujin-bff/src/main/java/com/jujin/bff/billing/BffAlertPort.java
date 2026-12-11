package com.jujin.bff.billing;

import java.time.Instant;

/** 账单超时告警外发端口；未配置时返回 SKIPPED，不能阻塞扣费/对账。 */
public interface BffAlertPort {

    record BillAlert(String turnId, String accountId, long waitMinutes,
                     String lastError, Instant createdAt) { }

    enum Status { SENT, FAILED, SKIPPED }

    record Delivery(Status status, String detail) {
        public static Delivery sent() { return new Delivery(Status.SENT, "ok"); }
        public static Delivery failed(String detail) {
            return new Delivery(Status.FAILED, detail == null ? "unknown" : detail);
        }
        public static Delivery skipped(String detail) {
            return new Delivery(Status.SKIPPED, detail == null ? "not configured" : detail);
        }
    }

    Delivery send(BillAlert alert);
}
