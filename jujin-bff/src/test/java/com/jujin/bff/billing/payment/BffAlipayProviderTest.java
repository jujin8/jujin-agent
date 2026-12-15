package com.jujin.bff.billing.payment;

import com.alipay.api.AlipayClient;
import com.alipay.api.domain.AlipayTradeFastpayRefundQueryModel;
import com.alipay.api.request.AlipayTradeFastpayRefundQueryRequest;
import com.alipay.api.request.AlipayTradeRefundRequest;
import com.alipay.api.response.AlipayTradeFastpayRefundQueryResponse;
import com.alipay.api.response.AlipayTradeRefundResponse;
import com.jujin.bff.billing.BffPaymentException;
import com.jujin.bff.billing.BffPaymentSettings;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.math.BigDecimal;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class BffAlipayProviderTest {

    private static final String KEY = "test-key";

    private static BffPaymentSettings settings() {
        return new BffPaymentSettings("", "", "", "", "", "", "",
            "2021000000000000", KEY, KEY,
            "http://127.0.0.1:1/gateway.do", "", 300);
    }

    @Test
    void refundMapsAlipaySuccessAndCarriesRefundRequestNo() throws Exception {
        var seen = new AtomicReference<String>();
        AlipayClient client = (AlipayClient) Proxy.newProxyInstance(
            BffAlipayProviderTest.class.getClassLoader(),
            new Class<?>[]{AlipayClient.class}, (proxy, method, args) -> {
                if ("execute".equals(method.getName()) && args != null
                        && args[0] instanceof AlipayTradeRefundRequest request) {
                    seen.set(request.getBizContent());
                    var response = new AlipayTradeRefundResponse();
                    response.setCode("10000");
                    response.setMsg("Success");
                    response.setBody("{\"code\":\"10000\"}");
                    return response;
                }
                return null;
            });
        var provider = new BffAlipayProvider(settings(), client);

        var result = provider.refund("topup-1", "refund-1", new BigDecimal("1.20"), "test");

        assertEquals("refund-1", result.refundId());
        assertEquals("SUCCESS", result.status());
        assertTrue(seen.get().contains("\"out_trade_no\":\"topup-1\""), seen.get());
        assertTrue(seen.get().contains("\"out_request_no\":\"refund-1\""), seen.get());
        assertTrue(seen.get().contains("\"refund_amount\":\"1.20\""), seen.get());
    }

    @Test
    void refundBusinessFailureReturnsFailedResult() {
        AlipayClient client = (AlipayClient) Proxy.newProxyInstance(
            BffAlipayProviderTest.class.getClassLoader(),
            new Class<?>[]{AlipayClient.class}, (proxy, method, args) -> {
                if ("execute".equals(method.getName())) {
                    var response = new AlipayTradeRefundResponse();
                    response.setCode("40004");
                    response.setMsg("Business Failed");
                    response.setSubCode("ACQ.TRADE_NOT_EXIST");
                    response.setSubMsg("ACQ.TRADE_NOT_EXIST");
                    return response;
                }
                return null;
            });
        var provider = new BffAlipayProvider(settings(), client);

        var result = provider.refund("topup-x", "refund-x", new BigDecimal("1.00"), "test");
        assertEquals("FAILED", result.status());
        assertTrue(result.raw().contains("ACQ.TRADE_NOT_EXIST"), result.raw());
    }

    @Test
    void refundSystemErrorIsUnknownOutcome() {
        AlipayClient client = (AlipayClient) Proxy.newProxyInstance(
            BffAlipayProviderTest.class.getClassLoader(),
            new Class<?>[]{AlipayClient.class}, (proxy, method, args) -> {
                if ("execute".equals(method.getName())) {
                    var response = new AlipayTradeRefundResponse();
                    response.setCode("40004");
                    response.setMsg("Business Failed");
                    response.setSubCode("ACQ.SYSTEM_ERROR");
                    response.setSubMsg("系统异常");
                    return response;
                }
                return null;
            });
        var provider = new BffAlipayProvider(settings(), client);

        var error = assertThrows(BffPaymentException.class,
            () -> provider.refund("topup-x", "refund-x", new BigDecimal("1.00"), "test"));
        assertEquals("ALIPAY_REFUND_UNKNOWN", error.code());
        assertEquals(502, error.status());
    }

    @Test
    void queryRefundMapsAlipayRefundStatusAndUsesOrderAndRefundNumbers() throws Exception {
        var seen = new AtomicReference<AlipayTradeFastpayRefundQueryRequest>();
        AlipayClient client = (AlipayClient) Proxy.newProxyInstance(
            BffAlipayProviderTest.class.getClassLoader(),
            new Class<?>[]{AlipayClient.class}, (proxy, method, args) -> {
                if ("execute".equals(method.getName()) && args != null
                        && args[0] instanceof AlipayTradeFastpayRefundQueryRequest request) {
                    seen.set(request);
                    var response = new AlipayTradeFastpayRefundQueryResponse();
                    response.setCode("10000");
                    response.setMsg("Success");
                    response.setRefundStatus("REFUND_SUCCESS");
                    response.setBody("{\"code\":\"10000\"}");
                    return response;
                }
                return null;
            });
        var provider = new BffAlipayProvider(settings(), client);

        var result = provider.queryRefund("topup-1", "refund-1");

        assertEquals("SUCCESS", result.status());
        var model = (AlipayTradeFastpayRefundQueryModel) seen.get().getBizModel();
        assertEquals("topup-1", model.getOutTradeNo());
        assertEquals("refund-1", model.getOutRequestNo());
    }

    @Test
    void queryRefundTreatsMissingRefundAsNotFound() throws Exception {
        AlipayClient client = (AlipayClient) Proxy.newProxyInstance(
            BffAlipayProviderTest.class.getClassLoader(),
            new Class<?>[]{AlipayClient.class}, (proxy, method, args) -> {
                if ("execute".equals(method.getName())) {
                    var response = new AlipayTradeFastpayRefundQueryResponse();
                    response.setCode("10000");
                    response.setMsg("Success");
                    response.setBody("{\"code\":\"10000\"}");
                    return response;
                }
                return null;
            });
        var provider = new BffAlipayProvider(settings(), client);

        assertEquals("NOT_FOUND", provider.queryRefund("topup-1", "refund-1").status());
    }

    @Test
    void queryRefundMapsTradeNotExistSubCodeToNotFound() throws Exception {
        AlipayClient client = (AlipayClient) Proxy.newProxyInstance(
            BffAlipayProviderTest.class.getClassLoader(),
            new Class<?>[]{AlipayClient.class}, (proxy, method, args) -> {
                if ("execute".equals(method.getName())) {
                    var response = new AlipayTradeFastpayRefundQueryResponse();
                    response.setCode("40004");
                    response.setMsg("Business Failed");
                    response.setSubCode("ACQ.TRADE_NOT_EXIST");
                    response.setSubMsg("trade not exist");
                    return response;
                }
                return null;
            });
        var provider = new BffAlipayProvider(settings(), client);

        assertEquals("NOT_FOUND", provider.queryRefund("topup-1", "refund-1").status());
    }
}
