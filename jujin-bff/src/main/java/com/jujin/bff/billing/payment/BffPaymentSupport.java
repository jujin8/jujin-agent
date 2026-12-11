package com.jujin.bff.billing.payment;

/** 支付 provider 共用的小工具。 */
final class BffPaymentSupport {

    private BffPaymentSupport() {}

    static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
