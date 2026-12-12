package com.jujin.agent.content.fetch;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * URL 准入闸 —— 把"抓网页"限制在公网 HTTP(S)，挡住内网与凭据。
 *
 * <p><b>为什么必须有</b>：抓取能力等于一个"从本机发任意请求"的原语。没有这道闸，
 * 一个被诱导的 URL 就能读到 {@code 127.0.0.1:8080} 上的自家服务、云元数据
 * （{@code 169.254.169.254}）、或局域网设备。这不是"风险提示"，是能力边界。
 *
 * <p><b>检查顺序</b>（先便宜后昂贵，任一不过即拒）：
 * <ol>
 *   <li>协议必须是 http / https</li>
 *   <li>URL 里不得内嵌凭据（{@code user:pass@host}）—— 会被日志与转发泄出去</li>
 *   <li>主机名黑名单：{@code localhost} / {@code *.local} / {@code *.internal}</li>
 *   <li>字面量 IP 必须在公网段（环回/私有/链路本地/CGNAT/组播/保留段全拒）</li>
 *   <li>主机名解析后的**任一**地址也不得落在上述段（挡 {@code evil.com → 127.0.0.1}）</li>
 * </ol>
 *
 * <p><b>已知残余风险（不掩盖）</b>：DNS rebinding —— 校验时解析到公网 IP、实际连接时
 * 解析到内网。彻底解决需要"解析一次然后按 IP 连"，而 {@code HttpClient} 不提供该能力。
 * 本闸把攻击面从"任意内网"降到"需要 rebinding 时序"；
 * 要完全关闭这类风险，正解是不让 agent 抓任意 URL，而是白名单域名。
 */
public final class SsrfGuard {

    private static final Pattern IPV4 = Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");

    private static final Pattern BLOCKED_HOST_SUFFIX = Pattern.compile(
        "(^|\\.)(localhost|local|internal|home\\.arpa)$", Pattern.CASE_INSENSITIVE);

    /** TCP ports for non-web services; a URL scheme alone must not turn SSRF into a port scanner. */
    private static final java.util.Set<Integer> NON_WEB_SERVICE_PORTS = java.util.Set.of(
        21, 22, 23, 25, 53, 110, 111, 135, 139, 143, 445, 465, 587, 993, 995,
        1433, 1521, 2049, 2375, 2376, 3306, 3389, 5432, 5900, 6379, 9200, 11211, 27017);

    private static final Duration DNS_TIMEOUT = Duration.ofSeconds(3);

    @FunctionalInterface
    interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private SsrfGuard() {}

    /** 判定结果（带原因，便于回灌给模型 / 记日志）。 */
    public record Verdict(boolean allowed, String reason) {
        public static Verdict ok() {
            return new Verdict(true, null);
        }

        public static Verdict deny(String reason) {
            return new Verdict(false, reason);
        }
    }

    /**
     * 是否允许抓取该 URL。
     *
     * @param rawUrl 原始 URL
     */
    public static Verdict check(String rawUrl) {
        return check(rawUrl, InetAddress::getAllByName, DNS_TIMEOUT);
    }

    static Verdict check(String rawUrl, HostResolver resolver, Duration dnsTimeout) {
        URI uri;
        try {
            uri = URI.create(rawUrl == null ? "" : rawUrl.trim());
        } catch (IllegalArgumentException e) {
            return Verdict.deny("URL 不合法：" + e.getMessage());
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!scheme.equals("http") && !scheme.equals("https")) {
            return Verdict.deny("只允许 http/https，实得: " + (scheme.isBlank() ? "（空）" : scheme));
        }
        if (uri.getUserInfo() != null && !uri.getUserInfo().isBlank()) {
            return Verdict.deny("URL 不得内嵌凭据（user:pass@host）");
        }
        int port = uri.getPort();
        if (port == 0 || port > 65535) {
            return Verdict.deny("URL 端口无效: " + port);
        }
        if (port >= 0 && NON_WEB_SERVICE_PORTS.contains(port)) {
            return Verdict.deny("拒绝非网页服务端口: " + port);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            return Verdict.deny("URL 缺少主机名");
        }
        String lowerHost = host.toLowerCase(Locale.ROOT);

        if (BLOCKED_HOST_SUFFIX.matcher(lowerHost).find()) {
            return Verdict.deny("拒绝本机/内网主机名: " + lowerHost);
        }

        // 字面量 IP：直接判段
        if (IPV4.matcher(lowerHost).matches() || lowerHost.contains(":")) {
            return checkLiteralIp(lowerHost);
        }

        // DNS 是同步阻塞调用，必须有独立 deadline；否则慢/恶意 DNS 可绕过 HTTP 请求超时。
        var task = new FutureTask<>(() -> resolver.resolve(lowerHost));
        Thread.ofVirtual().name("ssrf-dns-check").start(task);
        InetAddress[] addresses;
        try {
            addresses = task.get(Math.max(1, dnsTimeout.toMillis()), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            task.cancel(true);
            return Verdict.deny("DNS 解析超时，拒绝抓取: " + lowerHost);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            task.cancel(true);
            if (cause instanceof UnknownHostException) {
                // DNS 失败必须 fail-closed：否则攻击者可在校验阶段返回 NXDOMAIN，
                // 再于 HTTP 连接阶段把同一主机解析到内网地址。
                return Verdict.deny("无法解析主机名，拒绝抓取: " + lowerHost);
            }
            return Verdict.deny("DNS 解析失败，拒绝抓取: " + lowerHost);
        } catch (InterruptedException e) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            return Verdict.deny("DNS 解析被中断，拒绝抓取: " + lowerHost);
        }
        if (addresses == null || addresses.length == 0) {
            return Verdict.deny("DNS 未返回地址，拒绝抓取: " + host);
        }
        for (InetAddress addr : addresses) {
            String why = blockedReason(addr);
            if (why != null) {
                return Verdict.deny(lowerHost + " 解析到受限地址 " + addr.getHostAddress() + "（" + why + "）");
            }
        }
        return Verdict.ok();
    }

    /** 便捷布尔形式。 */
    public static boolean isAllowed(String rawUrl) {
        return check(rawUrl).allowed();
    }

    private static Verdict checkLiteralIp(String host) {
        try {
            var addr = InetAddress.getByName(host);
            String why = blockedReason(addr);
            return why == null ? Verdict.ok() : Verdict.deny("拒绝受限 IP " + host + "（" + why + "）");
        } catch (UnknownHostException e) {
            return Verdict.deny("IP 不合法: " + host);
        }
    }


    private static boolean allZero(byte[] bytes, int from, int to) {
        for (int i = from; i < to; i++) if (bytes[i] != 0) return false;
        return true;
    }

    /** 受限地址原因；{@code null} 表示公网可访问。 */
    static String blockedReason(InetAddress addr) {
        if (addr.isLoopbackAddress()) return "环回";
        if (addr.isAnyLocalAddress()) return "通配地址";
        if (addr.isLinkLocalAddress()) return "链路本地";
        if (addr.isSiteLocalAddress()) return "私有网段";
        if (addr.isMulticastAddress()) return "组播";

        byte[] b = addr.getAddress();
        if (b.length == 4) {
            int first = b[0] & 0xFF;
            int second = b[1] & 0xFF;
            // 云元数据服务（AWS/GCP/阿里云等统一在 169.254.169.254，已由链路本地覆盖）
            int third = b[2] & 0xFF;
            if (first == 100 && second >= 64 && second <= 127) return "CGNAT(100.64/10)";
            if (first == 0) return "保留段 0/8";
            if (first >= 240) return "保留段 240/4";
            if (first == 192 && second == 0 && (third == 0 || third == 2)) {
                return "保留段 192.0.0/24 或 TEST-NET-1";
            }
            if (first == 192 && second == 88 && third == 99) return "保留段 192.88.99/24";
            if (first == 198 && (second == 18 || second == 19)) return "基准测试保留段 198.18/15";
            if (first == 198 && second == 51 && third == 100) return "文档保留段 TEST-NET-2";
            if (first == 203 && second == 0 && third == 113) return "文档保留段 TEST-NET-3";
        } else if (b.length == 16) {
            // IPv4-mapped (::ffff:0:0/96) and deprecated IPv4-compatible (::/96)
            // forms must not bypass IPv4 loopback/private-range checks.
            if (allZero(b, 0, 10) && (b[10] & 0xFF) == 0xFF && (b[11] & 0xFF) == 0xFF) {
                return "IPv4-mapped IPv6";
            }
            if (allZero(b, 0, 12)) return "IPv4-compatible IPv6";
            // IPv6 唯一本地地址 fc00::/7
            if ((b[0] & 0xFE) == 0xFC) return "IPv6 唯一本地";
            int b0 = b[0] & 0xFF;
            int b1 = b[1] & 0xFF;
            int b2 = b[2] & 0xFF;
            int b3 = b[3] & 0xFF;
            // 文档用途地址 2001:db8::/32 不属于可抓取公网目标。
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x0D && b3 == 0xB8) {
                return "IPv6 文档保留段 2001:db8::/32";
            }
            // IETF benchmarking and ORCHID special-purpose ranges are not globally
            // reachable web destinations and must not be treated as public fetch targets.
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x02) {
                return "IPv6 benchmarking range 2001:2::/48";
            }
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00
                    && ((b3 & 0xF0) == 0x10 || (b3 & 0xF0) == 0x20)) {
                return "IPv6 ORCHID special-purpose range";
            }
            // Teredo (2001:0000::/32) 与 6to4 (2002::/16) 封装 IPv4 地址，
            // 可能把被拒绝的私网/环回 IPv4 重新包装成表面上的 IPv6 公网目标。
            if (b0 == 0x20 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) {
                return "IPv6 Teredo 过渡地址 2001:0000::/32";
            }
            if (b0 == 0x20 && b1 == 0x02) {
                return "IPv6 6to4 过渡地址 2002::/16";
            }
            // RFC 6052 well-known NAT64 prefix can translate embedded IPv4 targets.
            if (b0 == 0x00 && b1 == 0x64 && b2 == 0xFF && b3 == 0x9B
                    && allZero(b, 4, 12)) {
                return "IPv6 NAT64 well-known prefix 64:ff9b::/96";
            }
        }
        return null;
    }
}
