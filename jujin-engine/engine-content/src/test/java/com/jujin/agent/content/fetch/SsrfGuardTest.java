package com.jujin.agent.content.fetch;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * URL 准入闸 —— 抓取能力 = "从本机发任意请求"的原语，这道闸就是它的能力边界。
 */
class SsrfGuardTest {

    private static void allow(String url) {
        var v = SsrfGuard.check(url);
        assertTrue(v.allowed(), url + " 应放行，但被拒：" + v.reason());
    }

    private static void deny(String url, String expectInReason) {
        var v = SsrfGuard.check(url);
        assertFalse(v.allowed(), url + " 应被拒，但放行了");
        if (expectInReason != null) {
            assertTrue(v.reason().contains(expectInReason),
                "拒绝原因应含「" + expectInReason + "」，实得：" + v.reason());
        }
    }

    @Test
    void allowsPublicHttp() {
        allow("https://www.example.com/news/1");
        allow("http://example.com");
        allow("https://1.1.1.1/");
    }

    @Test
    void rejectsNonWebServicePortsButAllowsWebPorts() {
        deny("http://example.com:5432/", "非网页服务端口");
        deny("https://example.com:27017/", "非网页服务端口");
        deny("http://example.com:0/", "端口无效");
        deny("http://example.com:70000/", "端口无效");
        allow("http://example.com:8080/");
        allow("https://example.com:8443/");
    }

    @Test
    void rejectsNonHttpSchemes() {
        deny("file:///etc/passwd", "http");
        deny("ftp://example.com/x", "http");
        deny("gopher://127.0.0.1:6379/", "http");
        deny("javascript:alert(1)", "http");
    }

    @Test
    void rejectsCredentialsInUrl() {
        deny("https://user:pass@example.com/", "凭据");
        deny("https://token@example.com/", "凭据");
    }

    @Test
    void rejectsLoopbackLiterals() {
        deny("http://127.0.0.1:8080/api", "127.0.0.1");
        deny("http://127.1.2.3/", null);
        deny("http://0.0.0.0/", null);
    }

    @Test
    void rejectsPrivateRanges() {
        deny("http://10.0.0.5/", "私有");
        deny("http://192.168.1.1/", "私有");
        deny("http://172.16.0.1/", "私有");
        deny("http://172.31.255.254/", "私有");
    }

    @Test
    void rejectsCloudMetadata() {
        deny("http://169.254.169.254/latest/meta-data/", "链路本地");
    }

    @Test
    void rejectsBlockedHostnames() {
        deny("http://localhost:3000/", "本机");
        deny("http://LOCALHOST/", "本机");
        deny("http://printer.local/", "本机");
        deny("http://db.internal/", "本机");
    }

    @Test
    void rejectsCgnatAndReserved() {
        deny("http://100.64.0.1/", "CGNAT");
        deny("http://100.127.255.255/", "CGNAT");
        deny("http://240.0.0.1/", "保留");
    }

    @Test
    void rejectsUnresolvableHostnamesInsteadOfFailingOpen() {
        var verdict = SsrfGuard.check("https://host-that-must-not-exist.invalid/");
        assertFalse(verdict.allowed());
        assertTrue(verdict.reason().contains("无法解析主机名"), verdict.reason());
    }

    @Test
    void rejectsDocumentationAndBenchmarkAddressRanges() {
        deny("http://192.0.2.1/", "TEST-NET-1");
        deny("http://198.51.100.2/", "TEST-NET-2");
        deny("http://203.0.113.9/", "TEST-NET-3");
        deny("http://198.18.0.1/", "基准测试");
        deny("http://[2001:db8::1]/", "2001:db8::/32");
    }

    @Test
    void rejectsIpv6BenchmarkingAndOrchidRanges() {
        deny("http://[2001:2::1]/", "benchmarking");
        deny("http://[2001:10::1]/", "ORCHID");
        deny("http://[2001:20::1]/", "ORCHID");
    }

    @Test
    void rejectsIpv4CompatibleAndMappedIpv6Addresses() {
        deny("http://[::127.0.0.1]/", "IPv4-compatible");
        deny("http://[::ffff:192.168.1.1]/", null);
    }

    @Test
    void rejectsIpv6TransitionAndNat64Addresses() {
        deny("http://[2001:0:4136:e378:8000:63bf:3fff:fdd2]/", "Teredo");
        deny("http://[2002:7f00:1::1]/", "6to4");
        deny("http://[64:ff9b::7f00:1]/", "NAT64");
    }

    @Test
    void rejectsMalformed() {
        deny("", null);
        deny("不是URL", null);
        deny("http://", "URL 不合法");   // 解析阶段就拒，比"缺主机名"更早
    }

    @Test
    void doesNotOverBlock172Range() {
        allow("http://172.15.0.1/");
        allow("http://172.32.0.1/");
    }
    @Test
    void slowDnsResolutionIsRejectedWithinConfiguredDeadline() throws Exception {
        long started = System.nanoTime();
        var verdict = SsrfGuard.check("https://slow.example/",
            host -> {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new java.net.UnknownHostException("resolver interrupted");
                }
                return new InetAddress[] { InetAddress.getByAddress(new byte[] {8, 8, 8, 8}) };
            }, Duration.ofMillis(40));
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);

        assertFalse(verdict.allowed());
        assertTrue(verdict.reason().contains("DNS 解析超时"), verdict.reason());
        assertTrue(elapsedMs < 350, "DNS guard should return near its deadline, elapsed=" + elapsedMs);
    }

}
