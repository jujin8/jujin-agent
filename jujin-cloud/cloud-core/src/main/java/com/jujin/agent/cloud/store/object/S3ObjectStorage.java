package com.jujin.agent.cloud.store.object;

import com.jujin.agent.storage.object.ObjectStoragePort;
import com.jujin.freeway.ioc.symbol.SymbolSource;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.stream.Collectors;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

/**
 * S3 兼容对象存储（AWS S3 / MinIO / OSS S3 兼容模式），仅依赖 JDK HttpClient。
 *
 * <p>逻辑 bucket 映射为 `<key-prefix>/<bucket>/<key>`，因此一个物理 S3 bucket
 * 可承载 accounts/runs/backtest-results/batch-scores 等逻辑 bucket。
 */
public final class S3ObjectStorage implements ObjectStoragePort {

    private static final DateTimeFormatter AMZ_DATE =
        DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE_STAMP =
        DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);

    private final URI endpoint;
    private final String region;
    private final String bucket;
    private final String accessKey;
    private final String secretKey;
    private final String sessionToken;
    private final boolean pathStyle;
    private final String keyPrefix;
    private final HttpClient http = HttpClient.newBuilder()
        .connectTimeout(java.time.Duration.ofSeconds(10)).build();

    public S3ObjectStorage(String endpoint, String region, String bucket,
                           String accessKey, String secretKey, String sessionToken,
                           boolean pathStyle, String keyPrefix) {
        this.endpoint = URI.create(require(endpoint, "agent.object.s3.endpoint"));
        this.region = blankTo(region, "us-east-1");
        this.bucket = require(bucket, "agent.object.s3.bucket");
        this.accessKey = require(accessKey, "agent.object.s3.access-key");
        this.secretKey = require(secretKey, "agent.object.s3.secret-key");
        this.sessionToken = sessionToken == null ? "" : sessionToken;
        this.pathStyle = pathStyle;
        this.keyPrefix = stripSlashes(keyPrefix == null ? "" : keyPrefix);
    }

    public static S3ObjectStorage fromSymbols(SymbolSource symbols) {
        return new S3ObjectStorage(
            symbols.resolve("agent.object.s3.endpoint", ""),
            symbols.resolve("agent.object.s3.region", "us-east-1"),
            symbols.resolve("agent.object.s3.bucket", ""),
            symbols.resolve("agent.object.s3.access-key", ""),
            symbols.resolve("agent.object.s3.secret-key", ""),
            symbols.resolve("agent.object.s3.session-token", ""),
            !"false".equalsIgnoreCase(symbols.resolve("agent.object.s3.path-style", "true")),
            symbols.resolve("agent.object.s3.key-prefix", ""));
    }

    @Override
    public Optional<byte[]> get(String bucket, String key) throws IOException {
        byte[] body = getBytes(bucket, key);
        return body == null ? Optional.empty() : Optional.of(body);
    }

    @Override
    public Optional<InputStream> getStream(String bucket, String key) throws IOException {
        var response = sendStream("GET", uri(bucket, key, Map.of()), null);
        if (response.statusCode() == 404) {
            response.body().close();
            return Optional.empty();
        }
        if (response.statusCode() / 100 != 2) {
            try (InputStream in = response.body()) {
                throw failure("GET", response.statusCode(), readAll(in));
            }
        }
        return Optional.of(response.body());
    }

    @Override
    public void put(String bucket, String key, byte[] data, String contentType) throws IOException {
        if (data == null) throw new IOException("对象内容为空");
        var response = sendBytes("PUT", uri(bucket, key, Map.of()), data, contentType);
        check(response.statusCode(), "PUT", response.body());
    }

    @Override
    public void putStream(String bucket, String key, InputStream data, long sizeHint,
                          String contentType) throws IOException {
        if (data == null) throw new IOException("对象内容为空");
        var out = new ByteArrayOutputStream(sizeHint > 0 && sizeHint < Integer.MAX_VALUE
            ? (int) sizeHint : 8192);
        data.transferTo(out);
        put(bucket, key, out.toByteArray(), contentType);
    }

    @Override
    public void delete(String bucket, String key) throws IOException {
        var response = sendBytes("DELETE", uri(bucket, key, Map.of()), new byte[0], null);
        if (response.statusCode() != 404) check(response.statusCode(), "DELETE", response.body());
    }

    @Override
    public List<ObjectInfo> list(String bucket, String prefix) throws IOException {
        String fullPrefix = listPrefix(bucket, prefix);
        String continuation = null;
        var out = new ArrayList<ObjectInfo>();
        do {
            var page = fetchListPage(fullPrefix, continuation, 1000);
            out.addAll(page.items());
            continuation = page.nextToken();
        } while (continuation != null);
        out.sort(Comparator.comparing(ObjectInfo::modifiedAt).reversed());
        return List.copyOf(out);
    }

    /**
     * 服务端分页：按 S3 ListObjectsV2 key 字典序（与 Postgres 实现一致），
     * 只翻页到 offset+limit 覆盖的位置，不把整个 bucket 拉进内存。
     */
    @Override
    public List<ObjectInfo> list(String bucket, String prefix, int limit, int offset)
            throws IOException {
        String fullPrefix = listPrefix(bucket, prefix);
        long skip = Math.max(0, offset);
        int max = limit <= 0 ? ObjectStoragePort.DEFAULT_LIST_LIMIT : limit;
        long target = skip + max;
        var out = new ArrayList<ObjectInfo>();
        String continuation = null;
        long seen = 0;
        do {
            long remaining = target - seen;
            int pageSize = (int) Math.min(1000, Math.max(1, remaining));
            var page = fetchListPage(fullPrefix, continuation, pageSize);
            for (var info : page.items()) {
                if (seen++ < skip) continue;
                out.add(info);
                if (out.size() >= max) return List.copyOf(out);
            }
            continuation = page.nextToken();
        } while (continuation != null);
        return List.copyOf(out);
    }

    private String listPrefix(String bucket, String prefix) {
        String p = prefix == null ? "" : prefix;
        String fullPrefix = objectKey(bucket, p);
        // objectKey 会 strip 掉末尾斜杠：空串/目录前缀（以 / 结尾）要补回分隔符；
        // 非目录前缀（如 "latest-"）保持精确前缀，不能再擅自加 "/"。
        if (p.isEmpty() || p.endsWith("/")) {
            return fullPrefix.endsWith("/") ? fullPrefix : fullPrefix + "/";
        }
        return fullPrefix;
    }

    private record ListPage(List<ObjectInfo> items, String nextToken) {}

    private ListPage fetchListPage(String fullPrefix, String continuation, int maxKeys)
            throws IOException {
        var query = new LinkedHashMap<String, String>();
        query.put("list-type", "2");
        query.put("prefix", fullPrefix);
        query.put("max-keys", String.valueOf(Math.max(1, Math.min(1000, maxKeys))));
        if (continuation != null) query.put("continuation-token", continuation);
        var response = sendBytes("GET", listUri(query), new byte[0], null);
        check(response.statusCode(), "LIST", response.body());
        Document doc;
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            doc = factory.newDocumentBuilder()
                .parse(new ByteArrayInputStream(response.body()));
        } catch (Exception e) {
            throw new IOException("解析 S3 ListObjectsV2 响应失败", e);
        }
        var items = new ArrayList<ObjectInfo>();
        NodeList contents = doc.getElementsByTagName("Contents");
        for (int i = 0; i < contents.getLength(); i++) {
            var entry = (org.w3c.dom.Element) contents.item(i);
            String full = firstText(entry, "Key");
            if (full == null || !full.startsWith(fullPrefix)) continue;
            String logical = full.substring(fullPrefix.length());
            if (logical.isEmpty()) continue;
            long size = parseLong(firstText(entry, "Size"), 0);
            Instant modified = parseInstant(firstText(entry, "LastModified"));
            items.add(new ObjectInfo(logical, size, modified));
        }
        NodeList truncated = doc.getElementsByTagName("IsTruncated");
        boolean more = truncated.getLength() > 0
            && "true".equalsIgnoreCase(truncated.item(0).getTextContent());
        NodeList token = doc.getElementsByTagName("NextContinuationToken");
        String next = more && token.getLength() > 0 ? token.item(0).getTextContent() : null;
        return new ListPage(List.copyOf(items), next == null || next.isBlank() ? null : next);
    }

    private static String firstText(org.w3c.dom.Element parent, String tag) {
        NodeList nodes = parent.getElementsByTagName(tag);
        if (nodes.getLength() == 0) return null;
        return nodes.item(0).getTextContent();
    }

    private static long parseLong(String raw, long fallback) {
        try {
            return raw == null ? fallback : Long.parseLong(raw.strip());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static Instant parseInstant(String raw) {
        try {
            return raw == null || raw.isBlank() ? Instant.EPOCH : Instant.parse(raw.strip());
        } catch (java.time.format.DateTimeParseException e) {
            return Instant.EPOCH;
        }
    }

    private byte[] getBytes(String logicalBucket, String key) throws IOException {
        var response = sendBytes("GET", uri(logicalBucket, key, Map.of()), new byte[0], null);
        if (response.statusCode() == 404) return null;
        check(response.statusCode(), "GET", response.body());
        return response.body();
    }

    private HttpResponse<byte[]> sendBytes(String method, URI uri, byte[] body,
                                           String contentType) throws IOException {
        var request = signed(method, uri, body, contentType)
            .method(method, HttpRequest.BodyPublishers.ofByteArray(body)).build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofByteArray());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("S3 请求被中断", e);
        }
    }

    private HttpResponse<InputStream> sendStream(String method, URI uri, String contentType)
            throws IOException {
        var request = signed(method, uri, new byte[0], contentType)
            .method(method, HttpRequest.BodyPublishers.noBody()).build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("S3 请求被中断", e);
        }
    }

    private HttpRequest.Builder signed(String method, URI uri, byte[] body, String contentType)
            throws IOException {
        String payloadHash = hex(sha256(body));
        Instant now = Instant.now();
        String amzDate = AMZ_DATE.format(now);
        String dateStamp = DATE_STAMP.format(now);
        String host = uri.getPort() > 0 ? uri.getHost() + ":" + uri.getPort() : uri.getHost();

        var headers = new TreeMap<String, String>();
        headers.put("host", host);
        headers.put("x-amz-content-sha256", payloadHash);
        headers.put("x-amz-date", amzDate);
        if (!sessionToken.isBlank()) headers.put("x-amz-security-token", sessionToken);
        String canonicalHeaders = headers.entrySet().stream()
            .map(e -> e.getKey() + ":" + e.getValue().strip() + "\n")
            .collect(Collectors.joining());
        String signedHeaders = String.join(";", headers.keySet());

        String canonicalRequest = method + "\n" + canonicalUri(uri) + "\n"
            + canonicalQuery(uri) + "\n" + canonicalHeaders + "\n" + signedHeaders + "\n"
            + payloadHash;
        String scope = dateStamp + "/" + region + "/s3/aws4_request";
        String stringToSign = "AWS4-HMAC-SHA256\n" + amzDate + "\n" + scope + "\n"
            + hex(sha256(canonicalRequest.getBytes(StandardCharsets.UTF_8)));
        byte[] signingKey = hmac(hmac(hmac(hmac(
            ("AWS4" + secretKey).getBytes(StandardCharsets.UTF_8), dateStamp), region), "s3"),
            "aws4_request");
        String signature = hex(hmac(signingKey, stringToSign));

        var builder = HttpRequest.newBuilder(uri).timeout(java.time.Duration.ofSeconds(60))
            .header("x-amz-content-sha256", payloadHash)
            .header("x-amz-date", amzDate)
            .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + accessKey + "/" + scope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature);
        if (!sessionToken.isBlank()) builder.header("x-amz-security-token", sessionToken);
        if (contentType != null && !contentType.isBlank()) builder.header("Content-Type", contentType);
        return builder;
    }

    private URI uri(String logicalBucket, String key, Map<String, String> query) {
        return uriWithQuery(logicalBucket, query, objectKey(logicalBucket, key));
    }

    private URI listUri(Map<String, String> query) {
        return uriWithQuery(null, query, null);
    }

    private URI uriWithQuery(String logicalBucket, Map<String, String> query, String key) {
        String rawPath = key == null ? "" : encodePath(key);
        String base = endpoint.getScheme() + "://" + endpoint.getRawAuthority();
        String prefix = endpoint.getRawPath() == null ? "" : endpoint.getRawPath();
        if (!pathStyle) {
            base = endpoint.getScheme() + "://" + bucket + "." + endpoint.getHost()
                + (endpoint.getPort() > 0 ? ":" + endpoint.getPort() : "");
            prefix = "";
        }
        String path = stripTrailing(prefix) + (pathStyle ? "/" + bucket : "")
            + (rawPath.isEmpty() ? "/" : "/" + rawPath);
        String q = query.entrySet().stream()
            .sorted(Map.Entry.comparingByKey())
            .map(e -> encode(e.getKey()) + "=" + encode(e.getValue()))
            .collect(Collectors.joining("&"));
        return URI.create(base + path + (q.isEmpty() ? "" : "?" + q));
    }

    private String objectKey(String logicalBucket, String key) {
        String k = stripSlashes(key == null ? "" : key);
        String base = keyPrefix.isBlank() ? "" : keyPrefix + "/";
        return base + logicalBucket + (k.isEmpty() ? "" : "/" + k);
    }

    private static String canonicalUri(URI uri) {
        return uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
    }

    private static String canonicalQuery(URI uri) {
        String raw = uri.getRawQuery();
        if (raw == null || raw.isEmpty()) return "";
        return java.util.Arrays.stream(raw.split("&"))
            .sorted()
            .collect(Collectors.joining("&"));
    }

    private static String encodePath(String path) {
        return java.util.Arrays.stream(path.split("/", -1))
            .map(S3ObjectStorage::encode)
            .collect(Collectors.joining("/"));
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8)
            .replace("+", "%20").replace("%7E", "~").replace("*", "%2A");
    }

    private static String stripSlashes(String value) {
        return value == null ? "" : value.replaceAll("^/+|/+$", "");
    }

    private static String stripTrailing(String value) {
        return value == null ? "" : value.replaceAll("/+$", "");
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String require(String value, String name) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(name + " 未配置");
        return value.strip();
    }

    private static void check(int status, String op, byte[] body) throws IOException {
        if (status / 100 != 2) throw failure(op, status, body);
    }

    private static IOException failure(String op, int status, byte[] body) {
        return new IOException("S3 " + op + " 失败 HTTP " + status + ": "
            + new String(body == null ? new byte[0] : body, StandardCharsets.UTF_8));
    }

    private static byte[] readAll(InputStream in) throws IOException {
        return in.readAllBytes();
    }

    private static byte[] sha256(byte[] data) throws IOException {
        try { return MessageDigest.getInstance("SHA-256").digest(data); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IOException("SHA-256 不可用", e); }
    }

    private static byte[] hmac(byte[] key, String data) throws IOException {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new IOException("HMAC 计算失败", e);
        }
    }

    private static String hex(byte[] bytes) {
        return java.util.HexFormat.of().formatHex(bytes);
    }
}
