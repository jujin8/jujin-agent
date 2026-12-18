package com.jujin.bff.billing;

import com.jujin.bff.model.BffBill;
import com.jujin.bff.obs.BffLog;
import com.jujin.bff.port.BffBillStorePort;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

/** 账单超时与告警投递；只依赖账单端口和告警端口，不参与扣费。 */
public final class BffBillAlertService {

    private static final int BATCH = 50;

    private final BffBillStorePort bills;
    private final BffAlertPort alerts;
    private final Duration timeout;

    public BffBillAlertService(BffBillStorePort bills, BffAlertPort alerts,
                               BffAlertSettings settings) {
        this.bills = bills;
        this.alerts = alerts;
        this.timeout = Duration.ofMinutes(Math.max(1, settings.timeoutMinutes()));
    }

    /** 把到期的 PENDING 标成 TIMEOUT，并排入首次告警。 */
    public int reconcileTimeouts() {
        int changed = 0;
        List<BffBill> due = bills.timeoutDue(Instant.now().minus(timeout), BATCH);
        for (BffBill bill : due) {
            bills.markTimedOut(bill.id(), "等待 " + timeout.toMinutes() + " 分钟仍未结算");
            changed++;
        }
        if (changed > 0) {
            BffLog.info("billing_timeout", "count", String.valueOf(changed),
                "thresholdMinutes", String.valueOf(timeout.toMinutes()));
        }
        return changed;
    }

    /** 投递到期告警；未配置时落 DISABLED，失败退避，成功只发一次。 */
    public int deliverDueAlerts() {
        int sent = 0;
        for (var due : bills.alertDue(Instant.now(), BATCH)) {
            var bill = due.bill();
            if (!bills.claimAlert(bill.id())) continue;
            long wait = Math.max(0, Duration.between(bill.createdAt(), Instant.now()).toMinutes());
            BffAlertPort.Delivery result;
            try {
                result = alerts.send(new BffAlertPort.BillAlert(
                    bill.turnId(), bill.accountId(), wait, bill.lastError(), bill.createdAt()));
            } catch (RuntimeException sendErr) {
                result = BffAlertPort.Delivery.failed(
                    sendErr.getMessage() == null ? "alert send failed" : sendErr.getMessage());
            }
            try {
                if (result.status() == BffAlertPort.Status.SENT) {
                    bills.markAlertSent(bill.id());
                    sent++;
                    BffLog.info("billing_alert_sent", "turnId", bill.turnId(),
                        "accountId", bill.accountId(), "waitMinutes", String.valueOf(wait));
                } else if (result.status() == BffAlertPort.Status.SKIPPED) {
                    bills.markAlertDisabled(bill.id(), result.detail());
                    BffLog.warn("billing_alert_disabled", "turnId", bill.turnId(),
                        "detail", result.detail());
                } else {
                    long backoff = Math.min(300, 5L * (1L << Math.min(6, due.attempts())));
                    bills.markAlertFailed(bill.id(), result.detail(),
                        Instant.now().plusSeconds(backoff), due.attempts() + 1);
                    BffLog.warn("billing_alert_failed", "turnId", bill.turnId(),
                        "detail", result.detail());
                }
            } catch (RuntimeException e) {
                BffLog.error("billing_alert_update_failed", e, "turnId", bill.turnId());
            }
        }
        return sent;
    }
}
