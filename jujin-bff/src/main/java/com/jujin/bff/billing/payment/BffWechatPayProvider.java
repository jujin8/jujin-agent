package com.jujin.bff.billing.payment;

import com.jujin.bff.billing.BffPaymentSettings;
import com.jujin.bff.billing.BffPaymentException;
import com.wechat.pay.java.core.RSAAutoCertificateConfig;
import com.wechat.pay.java.core.notification.NotificationParser;
import com.wechat.pay.java.core.notification.RequestParam;
import com.wechat.pay.java.service.billdownload.BillDownloadService;
import com.wechat.pay.java.service.billdownload.model.BillType;
import com.wechat.pay.java.service.billdownload.model.GetTradeBillRequest;
import com.wechat.pay.java.service.payments.model.Transaction;
import com.wechat.pay.java.service.payments.nativepay.NativePayService;
import com.wechat.pay.java.service.payments.nativepay.model.Amount;
import com.wechat.pay.java.service.payments.nativepay.model.PrepayRequest;
import com.wechat.pay.java.service.payments.nativepay.model.PrepayResponse;
import com.wechat.pay.java.service.refund.RefundService;
import com.wechat.pay.java.service.refund.model.AmountReq;
import com.wechat.pay.java.service.refund.model.CreateRequest;
import com.wechat.pay.java.service.refund.model.Refund;
import com.wechat.pay.java.service.refund.model.Status;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;

/** 微信支付 API v3：Native 支付、通知验签解密、退款、交易账单。 */
public final class BffWechatPayProvider implements BffPaymentProvider {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    private final BffPaymentSettings config;
    private volatile RSAAutoCertificateConfig sdkConfig;

    public BffWechatPayProvider(BffPaymentSettings config) {
        this.config = config;
    }

    @Override public String id() { return "wechat"; }

    @Override public boolean enabled() {
        return !BffPaymentSupport.blank(config.wechatMchId()) && !BffPaymentSupport.blank(config.wechatAppId())
            && !BffPaymentSupport.blank(config.wechatSerialNo()) && !BffPaymentSupport.blank(config.wechatPrivateKeyPath())
            && !BffPaymentSupport.blank(config.wechatApiV3Key()) && !BffPaymentSupport.blank(config.wechatNotifyUrl());
    }

    private RSAAutoCertificateConfig sdk() {
        if (sdkConfig == null) {
            synchronized (this) {
                if (sdkConfig == null) {
                    sdkConfig = new RSAAutoCertificateConfig.Builder()
                        .merchantId(config.wechatMchId())
                        .privateKeyFromPath(config.wechatPrivateKeyPath())
                        .merchantSerialNumber(config.wechatSerialNo())
                        .apiV3Key(config.wechatApiV3Key())
                        .build();
                }
            }
        }
        return sdkConfig;
    }

    @Override
    public PayLink create(String orderId, BigDecimal amount, String description) {
        requireEnabled();
        var request = new PrepayRequest();
        request.setAppid(config.wechatAppId());
        request.setMchid(config.wechatMchId());
        request.setDescription(description == null || description.isBlank() ? "Jujin token topup" : description);
        request.setOutTradeNo(orderId);
        request.setNotifyUrl(config.wechatNotifyUrl());
        var amt = new Amount();
        amt.setTotal(fen(amount));
        amt.setCurrency("CNY");
        request.setAmount(amt);
        try {
            PrepayResponse response = new NativePayService.Builder().config(sdk()).build().prepay(request);
            if (response == null || response.getCodeUrl() == null || response.getCodeUrl().isBlank()) {
                throw new BffPaymentException(502, "WECHAT_PAY_LINK_FAILED", "微信支付未返回 code_url");
            }
            return new PayLink("QR", response.getCodeUrl(), response.toString());
        } catch (BffPaymentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BffPaymentException(502, "WECHAT_PAY_LINK_FAILED",
                "微信支付预下单失败: " + e.getMessage());
        }
    }

    @Override
    public Notification verify(Map<String, String> headers, String body, Map<String, String> form) {
        requireEnabled();
        try {
            var request = new RequestParam.Builder()
                .serialNumber(header(headers, "Wechatpay-Serial"))
                .timestamp(header(headers, "Wechatpay-Timestamp"))
                .nonce(header(headers, "Wechatpay-Nonce"))
                .signature(header(headers, "Wechatpay-Signature"))
                .body(body)
                .build();
            Transaction tx = new NotificationParser(sdk()).parse(request, Transaction.class);
            // 渠道身份：验签/解密只证明“微信发的”，还要证明“发给本商户/本应用”。
            if (!identityMatches(config.wechatMchId(), config.wechatAppId(),
                    tx.getMchid(), tx.getAppid())) {
                throw new BffPaymentException(401, "WECHAT_MERCHANT_MISMATCH",
                    "微信支付通知 mchid/appid 与配置不一致");
            }
            String status = switch (tx.getTradeState()) {
                case SUCCESS -> "SUCCESS";
                case CLOSED, REVOKED, PAYERROR -> "FAILED";
                default -> "PENDING";
            };
            BigDecimal amount = tx.getAmount() == null || tx.getAmount().getTotal() == null
                ? BigDecimal.ZERO
                : BigDecimal.valueOf(tx.getAmount().getTotal()).movePointLeft(2);
            return new Notification(
                tx.getTransactionId() == null ? tx.getOutTradeNo() : tx.getTransactionId(),
                tx.getOutTradeNo(), status, amount, body);
        } catch (BffPaymentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BffPaymentException(401, "WECHAT_SIGNATURE_INVALID",
                "微信支付通知验签/解密失败: " + e.getMessage());
        }
    }

    /**
     * 回调渠道身份判定：商户号与应用 ID 都必须与配置完全一致；
     * 配置缺失或通知缺失一律视为不一致（fail-closed）。
     */
    static boolean identityMatches(String configuredMchId, String configuredAppId,
                                   String notifiedMchId, String notifiedAppId) {
        return !BffPaymentSupport.blank(configuredMchId)
            && !BffPaymentSupport.blank(configuredAppId)
            && configuredMchId.equals(notifiedMchId)
            && configuredAppId.equals(notifiedAppId);
    }

    @Override
    public RefundResult refund(String orderId, String refundId, BigDecimal amount, String reason) {
        requireEnabled();
        var request = new CreateRequest();
        request.setOutTradeNo(orderId);
        request.setOutRefundNo(refundId);
        request.setReason(reason == null ? "refund" : reason);
        if (!BffPaymentSupport.blank(config.wechatRefundNotifyUrl())) request.setNotifyUrl(config.wechatRefundNotifyUrl());
        var amt = new AmountReq();
        amt.setRefund((long) fen(amount));
        amt.setTotal((long) fen(amount));
        amt.setCurrency("CNY");
        request.setAmount(amt);
        try {
            var refund = new RefundService.Builder().config(sdk()).build().create(request);
            Status status = refund == null ? null : refund.getStatus();
            return new RefundResult(refund == null ? refundId : refund.getOutRefundNo(),
                normalizeRefundStatus(status), refund == null ? "" : refund.toString());
        } catch (com.wechat.pay.java.core.exception.ServiceException e) {
            if (isUnknownRefundError(e.getHttpStatusCode(), e.getErrorCode())) throw e;
            return new RefundResult(refundId, "FAILED", e.getResponseBody());
        }
    }

    /** 退款请求遇到 5xx/限流/系统错误等视为结果未知；明确 4xx 业务拒绝视为 FAILED。 */
    static boolean isUnknownRefundError(int status, String errorCode) {
        if (status >= 500 || status == 408 || status == 429) return true;
        String code = errorCode == null ? "" : errorCode.toUpperCase(Locale.ROOT);
        return code.contains("SYSTEM_ERROR") || code.contains("FREQUENCY_LIMITED")
            || code.contains("RATE_LIMITED") || code.contains("SERVICE_UNAVAILABLE");
    }

    @Override
    public RefundResult queryRefund(String refundId) {
        requireEnabled();
        var request = new com.wechat.pay.java.service.refund.model.QueryByOutRefundNoRequest();
        request.setOutRefundNo(refundId);
        try {
            var refund = new RefundService.Builder().config(sdk()).build().queryByOutRefundNo(request);
            Status status = refund == null ? null : refund.getStatus();
            String state = normalizeRefundStatus(status);
            return new RefundResult(refund == null ? refundId
                : (refund.getOutRefundNo() == null ? refundId : refund.getOutRefundNo()),
                state, refund == null ? "" : refund.toString());
        } catch (com.wechat.pay.java.core.exception.ServiceException e) {
            if (isRefundNotFound(e)) {
                return new RefundResult(refundId, "NOT_FOUND", e.getResponseBody());
            }
            throw e;
        }
    }

    /** 微信退款状态站内映射：除 SUCCESS/PROCESSING 外都视为失败（CLOSED/ABNORMAL 等）。 */
    static String normalizeRefundStatus(Status status) {
        if (status == null) return "PROCESSING";
        return switch (status) {
            case SUCCESS -> "SUCCESS";
            case PROCESSING -> "PROCESSING";
            default -> "FAILED";
        };
    }

    private static boolean isRefundNotFound(
            com.wechat.pay.java.core.exception.ServiceException e) {
        return e.getHttpStatusCode() == 404
            || "RESOURCE_NOT_EXISTS".equalsIgnoreCase(e.getErrorCode());
    }

    @Override
    public RefundNotification verifyRefund(Map<String, String> headers, String body,
                                            Map<String, String> form) {
        requireEnabled();
        try {
            var request = new RequestParam.Builder()
                .serialNumber(header(headers, "Wechatpay-Serial"))
                .timestamp(header(headers, "Wechatpay-Timestamp"))
                .nonce(header(headers, "Wechatpay-Nonce"))
                .signature(header(headers, "Wechatpay-Signature"))
                .body(body)
                .build();
            Refund refund = new NotificationParser(sdk()).parse(request, Refund.class);
            String status = refund.getStatus() == null ? "PROCESSING" : switch (refund.getStatus()) {
                case SUCCESS -> "SUCCESS";
                case PROCESSING -> "PROCESSING";
                default -> "FAILED";
            };
            String baseEventId = refund.getRefundId() == null
                ? refund.getOutRefundNo() : refund.getRefundId();
            // 同一退款单会先后收到 PROCESSING/SUCCESS 等不同通知；事件键必须带状态，
            // 否则第一条处理后把后续状态变化也当成重复回调吞掉。
            return new RefundNotification(baseEventId + ":" + status,
                refund.getOutRefundNo(), status, body);
        } catch (RuntimeException e) {
            throw new BffPaymentException(401, "WECHAT_REFUND_SIGNATURE_INVALID",
                "微信退款通知验签/解密失败: " + e.getMessage());
        }
    }

    @Override
    public String billUrl(LocalDate date) {
        if (!enabled()) return null;
        var request = new GetTradeBillRequest();
        request.setBillDate(DATE.format(date));
        request.setBillType(BillType.ALL);
        var bill = new BillDownloadService.Builder().config(sdk()).build().getTradeBill(request);
        return bill == null ? null : bill.getDownloadUrl();
    }

    private void requireEnabled() {
        if (!enabled()) throw new BffPaymentException(503, "WECHAT_PAY_DISABLED", "微信支付未配置");
    }

    private static int fen(BigDecimal amount) {
        try {
            return amount.movePointRight(2).intValueExact();
        } catch (ArithmeticException e) {
            throw new BffPaymentException(400, "INVALID_AMOUNT", "微信支付金额必须精确到分");
        }
    }

    private static String header(Map<String, String> headers, String name) {
        if (headers == null) return "";
        for (var e : headers.entrySet()) {
            if (e.getKey().equalsIgnoreCase(name)) return e.getValue() == null ? "" : e.getValue();
        }
        return "";
    }
}
