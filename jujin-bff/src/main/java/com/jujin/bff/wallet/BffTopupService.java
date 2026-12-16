package com.jujin.bff.wallet;

import com.jujin.bff.billing.BffPaymentException;

import com.jujin.bff.billing.payment.BffPaymentProviderRegistry;
import com.jujin.bff.billing.payment.BffPaymentProvider;
import com.jujin.bff.model.BffTopup;
import com.jujin.bff.model.BffInsufficientFundsException;
import com.jujin.bff.port.BffAtomicRefundStore;
import com.jujin.bff.port.BffAtomicTopupStore;
import com.jujin.bff.port.BffTopupStorePort;
import com.jujin.bff.port.BffWalletStorePort;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.UUID;

/** 充值订单与钱包入账；只有验签回调可以推进 PAID。 */
public final class BffTopupService {

    /**
     * 渠道查无退款单（崩溃在扣款提交后、渠道调用前）的宽限次数：
     * 前两次回查仍按处理中退避，避免渠道短暂延迟/请求在途时误判；
     * 超过后使用原 refundRef（渠道幂等键）重发退款，不再按失败回退钱包。
     */
    private static final int REFUND_NOT_FOUND_GRACE_ATTEMPTS = 2;
    private static final String DEFAULT_REFUND_REASON = "refund";

    private final BffTopupStorePort topups;
    private final BffWalletStorePort wallets;
    private final BffPaymentProviderRegistry providers;

    public BffTopupService(BffTopupStorePort topups, BffWalletStorePort wallets) {
        this(topups, wallets, null);
    }

    public BffTopupService(BffTopupStorePort topups, BffWalletStorePort wallets,
                           BffPaymentProviderRegistry providers) {
        this.topups = topups;
        this.wallets = wallets;
        this.providers = providers;
    }

    public BffTopup create(String accountId, BigDecimal amount, String idempotencyKey)
            throws IOException {
        return create(accountId, amount, idempotencyKey, "generic", null);
    }

    public BffTopup create(String accountId, BigDecimal amount, String idempotencyKey,
                           String provider, String channel) throws IOException {
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("充值金额必须大于 0");
        }
        try {
            amount = amount.setScale(2, java.math.RoundingMode.UNNECESSARY);
        } catch (ArithmeticException e) {
            // 渠道金额只到分：入库前就拒绝超额小数，不能在渠道适配器里静默四舍五入
            // （否则回调金额与订单金额永远不一致，订单卡死在 PENDING）。
            throw new IllegalArgumentException("充值金额最多精确到分");
        }
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IllegalArgumentException("缺少 idempotencyKey");
        }
        String p = provider == null || provider.isBlank()
            ? "generic" : provider.strip().toLowerCase(java.util.Locale.ROOT);
        BffPaymentProvider gateway = null;
        if (!"generic".equals(p)) {
            if (providers == null) {
                throw new BffPaymentException(503, "PAYMENT_PROVIDER_UNAVAILABLE",
                    "支付渠道未装配");
            }
            gateway = providers.enabled(p).orElseThrow(() ->
                new BffPaymentException(503, p.toUpperCase(java.util.Locale.ROOT) + "_PAY_DISABLED",
                    p + " 支付未配置"));
        }
        var topup = topups.create(accountId, amount, "CNY", idempotencyKey.strip(), p, channel);
        if (topup.payUrl() == null && topup.status() == BffTopup.Status.PENDING) {
            // 幂等重试返回的是已落库订单：支付链接必须按**订单本身的**金额与渠道生成，
            // 不能用本次请求传入的 amount（同 key 换金额/渠道时会让渠道收款与订单不一致）。
            String persistedProvider = topup.provider() == null || topup.provider().isBlank()
                ? "generic" : topup.provider();
            BffPaymentProvider orderGateway = "generic".equals(persistedProvider)
                ? null : providers == null ? null : providers.enabled(persistedProvider)
                    .orElseThrow(() -> new BffPaymentException(503,
                        persistedProvider.toUpperCase(java.util.Locale.ROOT) + "_PAY_DISABLED",
                        persistedProvider + " 支付未配置"));
            if (orderGateway == null && !"generic".equals(persistedProvider)) {
                throw new BffPaymentException(503, "PAYMENT_PROVIDER_UNAVAILABLE", "支付渠道未装配");
            }
            if (orderGateway != null) {
                boolean claimed = true;
                if (topups instanceof BffAtomicTopupStore atomic) {
                    claimed = atomic.claimPayLink(topup.id());
                }
                if (!claimed) {
                    // 另一请求已认领链接生成：等它写回 URL，避免重复调渠道/覆盖链接。
                    for (int i = 0; i < 20; i++) {
                        var latest = topups.find(topup.id()).orElse(topup);
                        if (latest.payUrl() != null && !latest.payUrl().isBlank()) return latest;
                        try { Thread.sleep(50); } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return latest;
                        }
                    }
                    return topups.find(topup.id()).orElse(topup);
                }
                try {
                    BffPaymentProvider.PayLink link = orderGateway.create(topup.id(), topup.amount(),
                        "Jujin token topup");
                    if (link == null || link.url() == null || link.url().isBlank()) {
                        throw new BffPaymentException(502, "PAYMENT_LINK_FAILED", "支付渠道未返回支付链接");
                    }
                    topup = topups.attachPayUrl(topup.id(), link.url());
                } catch (IOException | RuntimeException e) {
                    if (topups instanceof BffAtomicTopupStore atomic) {
                        try { atomic.releasePayLink(topup.id()); } catch (RuntimeException ignored) { }
                    }
                    throw e;
                }
            }
        }
        return topup;
    }

    /** 兼容旧调用/generic 回调：不携带渠道通知金额，不做金额比对。 */
    public BffTopup markPaid(String topupId, String providerRef) throws IOException {
        return markPaid(topupId, providerRef, null);
    }

    /**
     * 渠道回调入账：PENDING 订单必须先校验渠道通知金额与订单金额一致
     * （{@link BigDecimal#compareTo}，忽略 5.0 与 5.00 的精度差异）。
     *
     * <p>不一致时抛 {@code 400 PAYMENT_AMOUNT_MISMATCH}，**订单状态与钱包都不动** ——
     * 由对账/人工处理，绝不能按订单金额静默入账。
     *
     * @param notifiedAmount 渠道回调金额；null = 不校验（generic 回调 / 兼容二参方法）
     */
    public BffTopup markPaid(String topupId, String providerRef, BigDecimal notifiedAmount)
            throws IOException {
        var topup = topups.find(topupId)
            .orElseThrow(() -> new IllegalArgumentException("充值订单不存在: " + topupId));
        if (topup.status() != BffTopup.Status.PENDING) return topup;
        if (notifiedAmount != null && topup.amount().compareTo(notifiedAmount) != 0) {
            throw new BffPaymentException(400, "PAYMENT_AMOUNT_MISMATCH",
                "回调金额与订单金额不一致：订单 " + topup.amount().toPlainString()
                    + "，通知 " + notifiedAmount.toPlainString());
        }
        if (topups instanceof BffAtomicTopupStore atomic) {
            // 状态 CAS 与钱包入账在同一事务，防并发 FAILED 覆盖/重复入账。
            return atomic.markPaidAndCredit(topup.id(),
                providerRef == null ? "" : providerRef, topup.amount());
        }
        wallets.credit(topup.accountId(), topup.amount(), "topup:" + topup.id());
        return topups.markPaid(topup.id(), providerRef == null ? "" : providerRef);
    }

    public BffTopup markFailed(String topupId) throws IOException {
        return topups.markFailed(topupId);
    }

    /**
     * 充值订单原路退款。PAID -> REFUNDING/REFUNDED；
     * 渠道处理中停 REFUNDING，由退款回调推进；失败回退 PAID。
     */
    public BffTopup refund(String accountId, String topupId, String reason) throws IOException {
        var topup = topups.find(topupId)
            .orElseThrow(() -> new BffPaymentException(404, "TOPUP_NOT_FOUND",
                "充值订单不存在: " + topupId));
        if (!topup.accountId().equals(accountId)) {
            throw new BffPaymentException(404, "TOPUP_NOT_FOUND", "充值订单不属于当前账户");
        }
        if (topup.status() == BffTopup.Status.REFUNDED) return topup;
        if (topup.status() == BffTopup.Status.REFUNDING) return topup;
        if (topup.status() != BffTopup.Status.PAID) {
            throw new BffPaymentException(409, "TOPUP_NOT_PAID", "只有已支付的充值订单可以退款");
        }
        String providerId = topup.provider() == null || topup.provider().isBlank()
            ? "generic" : topup.provider();
        BffPaymentProvider gateway = null;
        if (!"generic".equals(providerId)) {
            if (providers == null) {
                throw new BffPaymentException(503, "PAYMENT_PROVIDER_UNAVAILABLE", "支付渠道未装配");
            }
            gateway = providers.enabled(providerId).orElseThrow(() ->
                new BffPaymentException(503,
                    providerId.toUpperCase(java.util.Locale.ROOT) + "_PAY_DISABLED",
                    providerId + " 支付未配置"));
        }
        String refundRef = "refund_" + UUID.randomUUID();
        String refundReason = normalizeRefundReason(reason);
        var started = beginRefund(topupId, refundRef, accountId, topup.amount(), refundReason);
        // 并发/幂等保护：只有本次请求真正把 PAID 推进到 REFUNDING（refundRef 一致）才调用渠道。
        // 若另一请求已先开启退款（REFUNDING 但 refundRef 不同），必须直接返回当前订单，
        // 否则会用新的 refundRef 再退一次，甚至回滚别人的退款状态。
        if (started.status() != BffTopup.Status.REFUNDING
                || !refundRef.equals(started.refundRef())) {
            return started;
        }
        if (gateway == null) return topups.finishRefund(topupId, refundRef);
        BffPaymentProvider.RefundResult result;
        try {
            result = gateway.refund(topupId, refundRef, topup.amount(), refundReason);
        } catch (RuntimeException e) {
            // 网络超时/5xx/系统错误等结果未知：不得回退钱包，保持 REFUNDING 由对账继续处理。
            System.err.printf("[bff] topup refund outcome unknown id=%s ref=%s error=%s%n",
                topupId, refundRef, e.getMessage());
            scheduleRefundRetry(topupId, 0, 0);
            return topups.find(topupId).orElse(started);
        }
        String state = queryStatus(result);
        if ("SUCCESS".equals(state)) return topups.finishRefund(topupId, refundRef);
        if ("FAILED".equals(state)) {
            revertRefund(topupId, accountId, topup.amount(), refundRef);
            throw new BffPaymentException(502, "REFUND_FAILED",
                "渠道退款失败: " + ((result == null || result.raw() == null
                    || result.raw().isBlank()) ? "渠道拒绝" : result.raw()));
        }
        if (!"PROCESSING".equals(state)) {
            // 空状态/未知状态：按结果未知处理，后台继续回查/重发。
            scheduleRefundRetry(topupId, 0, 0);
        }
        return topups.find(topupId).orElse(started);
    }

    /**
     * PAID → REFUNDING + 扣钱包：生产 Postgres 走单事务原子操作；
     * 非原子 fake（测试）保留旧顺序作为 fallback。
     */
    private BffTopup beginRefund(String topupId, String refundRef, String accountId,
                                 BigDecimal amount, String reason) throws IOException {
        if (topups instanceof BffAtomicRefundStore atomic) {
            try {
                return atomic.beginRefundAndDebit(topupId, refundRef, reason);
            } catch (BffInsufficientFundsException e) {
                throw new BffPaymentException(409, "INSUFFICIENT_BALANCE",
                    "钱包余额不足以完成充值退款");
            }
        }
        var started = topups.beginRefund(topupId, refundRef, reason);
        if (started.status() != BffTopup.Status.REFUNDING
                || !refundRef.equals(started.refundRef())) {
            return started;
        }
        try {
            wallets.debit(accountId, amount, "refund-topup:" + topupId + ":" + refundRef);
            return started;
        } catch (BffInsufficientFundsException e) {
            topups.resetRefund(topupId, refundRef);
            throw new BffPaymentException(409, "INSUFFICIENT_BALANCE",
                "钱包余额不足以完成充值退款");
        }
    }

    /** 回滚 REFUNDING（渠道失败）：原子实现一事务内加回钱包并回 PAID。 */
    private void revertRefund(String topupId, String accountId, BigDecimal amount,
                             String refundRef) {
        try {
            if (topups instanceof BffAtomicRefundStore atomic) {
                atomic.revertRefundAndCredit(topupId, refundRef);
            } else {
                wallets.credit(accountId, amount, "refund-revert:" + refundRef);
                topups.resetRefund(topupId, refundRef);
            }
        } catch (IOException | RuntimeException ignored) {
            System.err.printf("[bff] topup refund revert failed id=%s ref=%s%n",
                topupId, refundRef);
        }
    }

    /**
     * 人工对账：按 topupId 或 refundRef 触发一次渠道退款状态查询，或由运营在渠道后台
     * 核实后显式给出 SUCCESS/FAILED（status 为空时只查询，不覆盖）。
     */
    public BffTopup manualReconcile(String topupId, String refundRef, String status)
            throws IOException {
        if ((topupId == null || topupId.isBlank())
                && (refundRef == null || refundRef.isBlank())) {
            throw new IllegalArgumentException("缺少 topupId 或 refundRef");
        }
        var topup = topupId != null && !topupId.isBlank()
            ? topups.find(topupId.strip())
                .orElseThrow(() -> new BffPaymentException(404, "TOPUP_NOT_FOUND",
                    "充值订单不存在: " + topupId))
            : topups.findByRefundRef(refundRef.strip())
                .orElseThrow(() -> new BffPaymentException(404, "REFUND_NOT_FOUND",
                    "退款记录不存在: " + refundRef));
        if (refundRef != null && !refundRef.isBlank()
                && !refundRef.strip().equals(topup.refundRef())) {
            throw new BffPaymentException(409, "REFUND_REF_STALE",
                "该退款号已被新的退款覆盖，请按订单当前 refundRef 处理");
        }

        if (status != null && !status.isBlank()) {
            String s = status.strip().toUpperCase(java.util.Locale.ROOT);
            if (!"SUCCESS".equals(s) && !"FAILED".equals(s)) {
                throw new BffPaymentException(400, "INVALID_REFUND_STATUS",
                    "status 只支持 SUCCESS/FAILED；查询渠道请省略 status");
            }
            if (topup.refundRef() == null || topup.refundRef().isBlank()) {
                throw new BffPaymentException(409, "REFUND_NOT_STARTED",
                    "订单没有进行中的退款");
            }
            var updated = completeRefund(topup.provider(), topup.refundRef(), s);
            System.err.printf("[bff] manual refund reconcile topup=%s ref=%s "
                    + "action=manual status=%s result=%s%n",
                topup.id(), topup.refundRef(), s, updated.status());
            return updated;
        }

        if (topup.status() == BffTopup.Status.REFUNDED) return topup;
        if (topup.status() != BffTopup.Status.REFUNDING
                || topup.refundRef() == null || topup.refundRef().isBlank()) {
            throw new BffPaymentException(409, "REFUND_NOT_PENDING",
                "订单没有待对账的退款");
        }
        String providerId = topup.provider() == null || topup.provider().isBlank()
            ? "generic" : topup.provider();
        BffPaymentProvider gateway = providers == null
            ? null : providers.any(providerId).orElse(null);
        if (gateway == null || !gateway.enabled()) {
            throw new BffPaymentException(503, "REFUND_PROVIDER_UNAVAILABLE",
                "退款渠道不可用，请人工核实后显式传 status");
        }
        try {
            var result = gateway.queryRefund(topup.id(), topup.refundRef());
            String queryState = queryStatus(result);
            if (queryState.isEmpty() || "PROCESSING".equals(queryState)
                    || "NOT_FOUND".equals(queryState)) {
                scheduleRefundRetry(topup.id(), 0, topup.refundReissueAttempts());
                System.err.printf("[bff] manual refund reconcile topup=%s ref=%s "
                        + "action=query result=%s%n",
                    topup.id(), topup.refundRef(),
                    queryState.isEmpty() ? "PROCESSING" : queryState);
                return topup;
            }
            // 渠道终态：SUCCESS 完成，其余（FAILED/CLOSED/ABNORMAL）回退钱包。
            String outcome = "SUCCESS".equals(queryState) ? "SUCCESS" : "FAILED";
            var updated = completeRefund(providerId, topup.refundRef(), outcome);
            System.err.printf("[bff] manual refund reconcile topup=%s ref=%s "
                    + "action=query result=%s state=%s%n",
                topup.id(), topup.refundRef(), queryState, updated.status());
            return updated;
        } catch (BffPaymentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BffPaymentException(502, "REFUND_QUERY_FAILED",
                e.getMessage() == null ? "退款状态查询失败" : e.getMessage());
        }
    }

    /**
     * 微信退款异步回调：SUCCESS 完成 REFUNDED，FAILED 回退 PAID（钱包已扣的金额退回）。
     */
    public BffTopup completeRefund(String provider, String refundRef, String status)
            throws IOException {
        var topup = topups.findByRefundRef(refundRef)
            .orElseThrow(() -> new BffPaymentException(404, "REFUND_NOT_FOUND",
                "退款记录不存在: " + refundRef));
        if (!refundRef.equals(topup.refundRef())) {
            // 旧退款号的晚到回调：订单已发起新退款，旧结果不能再改当前状态/钱包。
            System.err.printf("[bff] stale refund callback ignored ref=%s current=%s "
                    + "topup=%s status=%s order=%s%n", refundRef, topup.refundRef(),
                topup.id(), status, topup.status());
            return topup;
        }
        if (topup.status() == BffTopup.Status.REFUNDED) return topup;
        if ("FAILED".equalsIgnoreCase(status)) {
            if (topup.status() == BffTopup.Status.PAID) return topup;   // 回调重试：幂等
            if (topup.status() != BffTopup.Status.REFUNDING) return topup;
            if (topups instanceof BffAtomicRefundStore atomic) {
                return atomic.revertRefundAndCredit(topup.id(), refundRef);
            }
            wallets.credit(topup.accountId(), topup.amount(),
                "refund-revert:" + topup.refundRef());
            return topups.resetRefund(topup.id(), refundRef);
        }
        if (topup.status() != BffTopup.Status.REFUNDING) {
            throw new BffPaymentException(409, "REFUND_NOT_PENDING", "退款不在处理中");
        }
        if ("SUCCESS".equalsIgnoreCase(status)) {
            return topups.finishRefund(topup.id(), refundRef);
        }
        return topup;
    }

    /**
     * 对 REFUNDING 的充值订单主动向渠道回查退款状态；回调丢失时由后台对账推进。
     * 成功 REFUNDED，失败退回钱包并恢复 PAID，处理中安排下一次。
     */
    public int reconcileRefunds() {
        int changed = 0;
        for (var due : topups.refundsDue(java.time.Instant.now(), 50)) {
            var topup = due.topup();
            String providerId = topup.provider() == null || topup.provider().isBlank()
                ? "generic" : topup.provider();
            if ("generic".equalsIgnoreCase(providerId)) {
                // generic 没有渠道可查：崩溃后 REFUNDING 只能由这里收尾，否则永远卡住。
                // 原子实现会先看扣款流水：旧代码留下的“REFUNDING 但没扣款”只能回 PAID。
                try {
                    var settled = topups instanceof BffAtomicRefundStore atomic
                        ? atomic.reconcileGenericRefund(topup.id(), topup.refundRef())
                        : topups.finishRefund(topup.id(), topup.refundRef());
                    if (settled.status() == BffTopup.Status.REFUNDED) {
                        changed++;
                    }
                } catch (RuntimeException | IOException e) {
                    System.err.printf("[bff] generic refund finish failed id=%s error=%s%n",
                        topup.id(), e.getMessage());
                    scheduleRefundRetry(topup.id(), due.attempts(), due.reissueAttempts());
                }
                continue;
            }
            BffPaymentProvider gateway = providers == null ? null : providers.any(providerId).orElse(null);
            if (gateway == null || !gateway.enabled() || topup.refundRef() == null) {
                scheduleRefundRetry(topup.id(), due.attempts(), due.reissueAttempts());
                continue;
            }
            try {
                var result = gateway.queryRefund(topup.id(), topup.refundRef());
                String status = queryStatus(result);
                if (status.isEmpty() || "PROCESSING".equals(status)) {
                    scheduleRefundRetry(topup.id(), due.attempts(), due.reissueAttempts());
                    continue;
                }
                if ("NOT_FOUND".equals(status)) {
                    // 扣款提交后、渠道请求前崩溃：渠道无退款单。前两次先退避宽限，
                    // 之后用原 refundRef（渠道幂等键）重发；重发失败/未知也保持
                    // REFUNDING 继续回查，绝不因查无单直接回退钱包。
                    if (due.attempts() < REFUND_NOT_FOUND_GRACE_ATTEMPTS) {
                        scheduleRefundRetry(topup.id(), due.attempts(), due.reissueAttempts());
                        continue;
                    }
                    if (reissueRefund(gateway, topup, due.attempts(), due.reissueAttempts())) {
                        changed++;
                    }
                    continue;
                }
                String outcome = "SUCCESS".equals(status) ? "SUCCESS" : "FAILED";
                var updated = completeRefund(providerId, topup.refundRef(), outcome);
                if (updated.status() == BffTopup.Status.REFUNDED) changed++;
            } catch (RuntimeException | IOException e) {
                System.err.printf("[bff] topup refund query failed id=%s ref=%s error=%s%n",
                    topup.id(), topup.refundRef(), e.getMessage());
                scheduleRefundRetry(topup.id(), due.attempts(), due.reissueAttempts());
            }
        }
        return changed;
    }

    /**
     * 使用原 refundRef 重发退款（渠道以 out_refund_no/out_request_no 幂等）。
     * 只有渠道明确 SUCCESS 才完成；明确 FAILED 才回退钱包；PROCESSING/未知保持
     * REFUNDING 并累计 reissueAttempts 后继续退避回查。
     */
    private boolean reissueRefund(BffPaymentProvider gateway, BffTopup topup,
                                  int attempts, int reissueAttempts) {
        String reason = normalizeRefundReason(topup.refundReason());
        int nextReissueAttempts = reissueAttempts + 1;
        try {
            topups.markRefundReissueAttempt(topup.id(), nextReissueAttempts);
        } catch (RuntimeException e) {
            System.err.printf("[bff] topup refund reissue counter failed id=%s ref=%s error=%s%n",
                topup.id(), topup.refundRef(), e.getMessage());
        }
        BffPaymentProvider.RefundResult result;
        try {
            result = gateway.refund(topup.id(), topup.refundRef(), topup.amount(), reason);
        } catch (RuntimeException e) {
            System.err.printf("[bff] topup refund reissue unknown id=%s ref=%s attempt=%d error=%s%n",
                topup.id(), topup.refundRef(), nextReissueAttempts, e.getMessage());
            scheduleRefundRetry(topup.id(), attempts, nextReissueAttempts);
            return false;
        }
        String state = queryStatus(result);
        try {
            if ("SUCCESS".equals(state)) {
                var updated = completeRefund(topup.provider(), topup.refundRef(), "SUCCESS");
                boolean done = updated.status() == BffTopup.Status.REFUNDED;
                System.err.printf("[bff] topup refund reissued id=%s ref=%s attempt=%d "
                        + "result=%s state=%s%n",
                    topup.id(), topup.refundRef(), nextReissueAttempts, state, updated.status());
                if (!done) scheduleRefundRetry(topup.id(), attempts, nextReissueAttempts);
                return done;
            }
            if ("FAILED".equals(state)) {
                var updated = completeRefund(topup.provider(), topup.refundRef(), "FAILED");
                System.err.printf("[bff] topup refund reissue rejected id=%s ref=%s attempt=%d "
                        + "result=%s state=%s%n",
                    topup.id(), topup.refundRef(), nextReissueAttempts, state, updated.status());
                return false;
            }
            System.err.printf("[bff] topup refund reissued pending id=%s ref=%s attempt=%d "
                    + "result=%s%n",
                topup.id(), topup.refundRef(), nextReissueAttempts,
                state.isEmpty() ? "UNKNOWN" : state);
            scheduleRefundRetry(topup.id(), attempts, nextReissueAttempts);
            return false;
        } catch (IOException | RuntimeException e) {
            System.err.printf("[bff] topup refund reissue settle failed id=%s ref=%s "
                    + "attempt=%d error=%s%n",
                topup.id(), topup.refundRef(), nextReissueAttempts, e.getMessage());
            scheduleRefundRetry(topup.id(), attempts, nextReissueAttempts);
            return false;
        }
    }

    private static String normalizeRefundReason(String reason) {
        return reason == null || reason.isBlank() ? DEFAULT_REFUND_REASON : reason.strip();
    }

    private static String queryStatus(BffPaymentProvider.RefundResult result) {
        if (result == null || result.status() == null) return "";
        return result.status().strip().toUpperCase(java.util.Locale.ROOT);
    }

    private void scheduleRefundRetry(String id, int attempts, int reissueAttempts) {
        long backoff = Math.min(300, 10L * (1L << Math.min(5, Math.max(0, attempts))));
        try {
            topups.markRefundChecked(id,
                java.time.Instant.now().plusSeconds(backoff), attempts + 1, reissueAttempts);
        } catch (RuntimeException e) {
            System.err.printf("[bff] topup refund schedule failed id=%s error=%s%n",
                id, e.getMessage());
        }
    }

    public java.util.List<BffTopup> list(String accountId, int limit) {
        return topups.list(accountId, limit);
    }
}
