package com.jujin.bff.billing;

import com.jujin.bff.model.BffBill;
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
        if (changed > 0) System.err.printf("[bff] billing timeout count=%d thresholdMinutes=%d%n",
            changed, timeout.toMinutes());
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
                    System.err.printf("[bff] billing alert sent turn=%s account=%s wait=%dmin%n",
                        bill.turnId(), bill.accountId(), wait);
                } else if (result.status() == BffAlertPort.Status.SKIPPED) {
                    bills.markAlertDisabled(bill.id(), result.detail());
                    System.err.printf("[bff] billing alert disabled turn=%s detail=%s%n",
                        bill.turnId(), result.detail());
                } else {
                    long backoff = Math.min(300, 5L * (1L << Math.min(6, due.attempts())));
                    bills.markAlertFailed(bill.id(), result.detail(),
                        Instant.now().plusSeconds(backoff), due.attempts() + 1);
                    System.err.printf("[bff] billing alert failed turn=%s detail=%s%n",
                        bill.turnId(), result.detail());
                }
            } catch (RuntimeException e) {
                System.err.printf("[bff] billing alert update failed turn=%s error=%s%n",
                    bill.turnId(), e.getMessage());
            }
        }
        return sent;
    }
}
