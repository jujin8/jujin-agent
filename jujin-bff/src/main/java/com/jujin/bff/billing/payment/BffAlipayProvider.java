package com.jujin.bff.billing.payment;

import com.alipay.api.AlipayClient;
import com.alipay.api.DefaultAlipayClient;
import com.alipay.api.domain.AlipayDataDataserviceBillDownloadurlQueryModel;
import com.alipay.api.request.AlipayDataDataserviceBillDownloadurlQueryRequest;
import com.alipay.api.request.AlipayTradePrecreateRequest;
import com.alipay.api.domain.AlipayTradeFastpayRefundQueryModel;
import com.alipay.api.request.AlipayTradeFastpayRefundQueryRequest;
import com.alipay.api.request.AlipayTradeRefundRequest;
import com.alipay.api.response.AlipayDataDataserviceBillDownloadurlQueryResponse;
import com.alipay.api.response.AlipayTradeFastpayRefundQueryResponse;
import com.alipay.api.response.AlipayTradePrecreateResponse;
import com.alipay.api.response.AlipayTradeRefundResponse;
import com.alipay.api.internal.util.AlipaySignature;
import com.jujin.bff.billing.BffPaymentSettings;
import com.jujin.bff.billing.BffPaymentException;
import com.jujin.bff.json.BffJson;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** 支付宝当面付（预创建二维码）、异步通知验签、退款与账单下载。 */
public final class BffAlipayProvider implements BffPaymentProvider {

    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final DateTimeFormatter NOTIFY_TIME =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private final BffPaymentSettings config;
    private volatile AlipayClient client;

    public BffAlipayProvider(BffPaymentSettings config) {
        this.config = config;
    }

    /** 测试/嵌入用：注入已经配置好的 ALIPAY 客户端，避免重复创建 SDK 客户端。 */
    BffAlipayProvider(BffPaymentSettings config, AlipayClient client) {
        this.config = config;
        this.client = client;
    }

    @Override public String id() { return "alipay"; }

    @Override public boolean enabled() {
        return !BffPaymentSupport.blank(config.alipayAppId()) && !BffPaymentSupport.blank(config.alipayPrivateKey())
            && !BffPaymentSupport.blank(config.alipayPublicKey());
    }

    private AlipayClient client() {
        if (client == null) {
            synchronized (this) {
                if (client == null) {
                    client = DefaultAlipayClient.builder(config.alipayGateway(),
                            config.alipayAppId(), config.alipayPrivateKey())
                        .alipayPublicKey(config.alipayPublicKey())
                        .build();
                }
            }
        }
        return client;
    }

    @Override
    public PayLink create(String orderId, BigDecimal amount, String description) {
        requireEnabled();
        try {
            var request = new AlipayTradePrecreateRequest();
            if (!BffPaymentSupport.blank(config.alipayNotifyUrl())) request.setNotifyUrl(config.alipayNotifyUrl());
            var biz = new LinkedHashMap<String, Object>();
            biz.put("out_trade_no", orderId);
            biz.put("total_amount", amount.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
            biz.put("subject", description == null || description.isBlank()
                ? "Jujin token topup" : description);
            request.setBizContent(BffJson.object(biz));
            AlipayTradePrecreateResponse response = client().execute(request);
            if (response == null || !response.isSuccess()) {
                throw new BffPaymentException(502, "ALIPAY_PAY_LINK_FAILED", alipayError(response));
            }
            return new PayLink("QR", response.getQrCode(), response.getBody());
        } catch (BffPaymentException e) {
            throw e;
        } catch (Exception e) {
            throw new BffPaymentException(502, "ALIPAY_PAY_LINK_FAILED", "支付宝预下单失败: " + e.getMessage());
        }
    }

    @Override
    public Notification verify(Map<String, String> headers, String body, Map<String, String> form) {
        requireEnabled();
        try {
            boolean ok = AlipaySignature.rsaCheckV1(form, config.alipayPublicKey(),
                "UTF-8", "RSA2");
            if (!ok) throw new BffPaymentException(401, "ALIPAY_SIGNATURE_INVALID", "支付宝通知验签失败");
            // 渠道身份：同一套支付宝密钥下可能有多个应用，必须确认 app_id 就是本商户。
            String appId = form.get("app_id");
            if (BffPaymentSupport.blank(appId)
                    || !appId.strip().equals(config.alipayAppId())) {
                throw new BffPaymentException(401, "ALIPAY_APP_ID_MISMATCH",
                    "支付宝通知 app_id 与配置不一致");
            }
            // 验签只证明“报文没被改”，不证明“不是重放”：时间戳缺失或超出容差都拒绝。
            // 缺失即拒绝是刻意选择：旧格式通知若不带时间无法判断新鲜度，宁可让渠道重试/人工核对。
            String timestamp = form.get("timestamp");
            if (BffPaymentSupport.blank(timestamp)) timestamp = form.get("notify_time");
            if (BffPaymentSupport.blank(timestamp)) {
                throw new BffPaymentException(401, "REPLAY_REJECTED",
                    "支付宝通知缺少 timestamp/notify_time，无法判断重放");
            }
            Instant notifiedAt;
            try {
                notifiedAt = LocalDateTime.parse(timestamp.strip(), NOTIFY_TIME)
                    .atZone(SHANGHAI).toInstant();
            } catch (DateTimeParseException e) {
                throw new BffPaymentException(401, "REPLAY_REJECTED",
                    "支付宝通知时间格式非法: " + timestamp);
            }
            long skew = Math.abs(java.time.Duration.between(notifiedAt, Instant.now()).getSeconds());
            if (skew > config.paymentCallbackToleranceSeconds()) {
                throw new BffPaymentException(401, "REPLAY_REJECTED",
                    "支付宝通知时间超出重放窗口: " + timestamp);
            }
            String tradeStatus = form.getOrDefault("trade_status", "");
            String status = switch (tradeStatus) {
                case "TRADE_SUCCESS", "TRADE_FINISHED" -> "SUCCESS";
                case "TRADE_CLOSED" -> "FAILED";
                default -> "PENDING";
            };
            BigDecimal amount = new BigDecimal(form.getOrDefault("total_amount", "0"));
            String eventId = form.getOrDefault("notify_id",
                form.getOrDefault("trade_no", form.getOrDefault("out_trade_no", "")));
            return new Notification(eventId, form.get("out_trade_no"), status, amount, body);
        } catch (BffPaymentException e) {
            throw e;
        } catch (Exception e) {
            throw new BffPaymentException(401, "ALIPAY_SIGNATURE_INVALID", "支付宝通知验签失败: " + e.getMessage());
        }
    }

    @Override
    public RefundResult refund(String orderId, String refundId, BigDecimal amount, String reason) {
        requireEnabled();
        try {
            var request = new AlipayTradeRefundRequest();
            var biz = new LinkedHashMap<String, Object>();
            biz.put("out_trade_no", orderId);
            biz.put("out_request_no", refundId);
            biz.put("refund_amount", amount.setScale(2, java.math.RoundingMode.HALF_UP).toPlainString());
            biz.put("refund_reason", reason == null ? "refund" : reason);
            request.setBizContent(BffJson.object(biz));
            AlipayTradeRefundResponse response = client().execute(request);
            if (response == null) {
                throw new BffPaymentException(502, "ALIPAY_REFUND_UNKNOWN", "支付宝退款响应为空");
            }
            if (!response.isSuccess()) {
                if (isUnknownRefundError(response)) {
                    throw new BffPaymentException(502, "ALIPAY_REFUND_UNKNOWN", alipayError(response));
                }
                return new RefundResult(refundId, "FAILED", alipayError(response));
            }
            return new RefundResult(refundId, "SUCCESS", response.getBody());
        } catch (BffPaymentException e) {
            throw e;
        } catch (Exception e) {
            throw new BffPaymentException(502, "ALIPAY_REFUND_UNKNOWN",
                "支付宝退款结果未知: " + e.getMessage());
        }
    }

    /** 支付宝服务不可用/系统错误/未知错误等属于结果未知，不能据此回退钱包。 */
    static boolean isUnknownRefundError(com.alipay.api.AlipayResponse response) {
        if (response == null) return true;
        String code = response.getCode() == null ? "" : response.getCode().strip();
        String subCode = response.getSubCode() == null ? "" : response.getSubCode().strip();
        if ("20000".equals(code) || "20001".equals(code)) return true;
        String text = (code + " " + subCode).toUpperCase(Locale.ROOT);
        return text.contains("SYSTEM_ERROR") || text.contains("UNKNOW")
            || text.contains("TIMEOUT") || text.contains("SERVICE_UNAVAILABLE")
            || text.contains("SYSTEM_EXCEPTION");
    }

    @Override
    public RefundResult queryRefund(String orderId, String refundId) {
        requireEnabled();
        try {
            var request = new AlipayTradeFastpayRefundQueryRequest();
            var model = new AlipayTradeFastpayRefundQueryModel();
            model.setOutTradeNo(orderId);
            model.setOutRequestNo(refundId);
            request.setBizModel(model);
            AlipayTradeFastpayRefundQueryResponse response = client().execute(request);
            if (response == null) {
                return new RefundResult(refundId, "NOT_FOUND", "");
            }
            if (!response.isSuccess()) {
                String subCode = response.getSubCode() == null ? "" : response.getSubCode();
                if ("ACQ.TRADE_NOT_EXIST".equals(subCode)
                        || subCode.toUpperCase(Locale.ROOT).contains("NOT_EXIST")) {
                    return new RefundResult(refundId, "NOT_FOUND", response.getBody());
                }
                throw new BffPaymentException(502, "ALIPAY_REFUND_QUERY_FAILED",
                    alipayError(response));
            }
            String status = response.getRefundStatus() == null
                ? "" : response.getRefundStatus().strip();
            String state = "REFUND_SUCCESS".equalsIgnoreCase(status) ? "SUCCESS"
                : (status.isEmpty() ? "NOT_FOUND" : "PROCESSING");
            return new RefundResult(refundId, state, response.getBody());
        } catch (BffPaymentException e) {
            throw e;
        } catch (Exception e) {
            throw new BffPaymentException(502, "ALIPAY_REFUND_QUERY_FAILED",
                "支付宝退款状态查询失败: " + e.getMessage());
        }
    }

    @Override
    public RefundNotification verifyRefund(Map<String, String> headers, String body,
                                           Map<String, String> form) {
        throw new BffPaymentException(400, "ALIPAY_REFUND_CALLBACK_UNSUPPORTED",
            "支付宝退款为同步接口，不需要退款回调");
    }

    @Override
    public String billUrl(LocalDate date) {
        if (!enabled()) return null;
        try {
            var request = new AlipayDataDataserviceBillDownloadurlQueryRequest();
            var model = new AlipayDataDataserviceBillDownloadurlQueryModel();
            model.setBillDate(DATE.format(date));
            model.setBillType("trade");
            request.setBizModel(model);
            AlipayDataDataserviceBillDownloadurlQueryResponse response = client().execute(request);
            return response != null && response.isSuccess() ? response.getBillDownloadUrl() : null;
        } catch (Exception e) {
            throw new BffPaymentException(502, "ALIPAY_BILL_FAILED", "支付宝账单获取失败: " + e.getMessage());
        }
    }

    private void requireEnabled() {
        if (!enabled()) throw new BffPaymentException(503, "ALIPAY_DISABLED", "支付宝支付未配置");
    }

    private static String alipayError(com.alipay.api.AlipayResponse response) {
        if (response == null) return "空响应";
        return response.getSubMsg() == null ? response.getMsg() : response.getSubMsg();
    }

}
