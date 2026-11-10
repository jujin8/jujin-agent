package com.jujin.agent.market.client;

import com.jujin.agent.storage.KLineBar;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.BufferUnderflowException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.time.Duration;
import java.time.LocalDate;
import java.util.*;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class MootdxClient {

    private static final Logger LOG = LoggerFactory.getLogger(MootdxClient.class);

    private static final int PORT = 7709;
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(10);

    private static final String[][] SERVERS = {
        {"119.97.185.59"}, {"124.70.133.119"}, {"116.205.183.150"},
        {"123.60.73.44"},  {"116.205.163.254"}, {"121.36.225.169"},
        {"123.60.70.228"}, {"124.71.9.153"},    {"110.41.147.114"},
        {"124.71.187.122"},
    };

    /**
     * 新版握手（2025+ 主站）：单包建立连接（Type=0x000D, Data=[0x01], MsgID=0）。
     * 旧版三包握手（SETUP1/2/3 含"大智慧证券"登录包）已被主站拒绝——
     * 服务器明文返回"客户端与行情主站不匹配,不能使用!"。
     * 参考 injoyai/tdx（2024-11 起测试通过）的 MConnect 帧。
     */
    private static final byte[] MCONNECT = hexToBytes("0c0000000001030003000d0001");

    public enum Period {
        DAILY(9), WEEKLY(5), MONTHLY(6);
        final int code; Period(int c) { this.code = c; }
    }

    public record KLineEntry(LocalDate date, BigDecimal open, BigDecimal high,
                             BigDecimal low, BigDecimal close, long volume, BigDecimal amount)
                             implements KLineBar {}

    public List<KLineEntry> kline(String code, Period period, int count) throws IOException {
        return kline(List.of(code), period, count).getOrDefault(code, List.of());
    }

    public Map<String, List<KLineEntry>> kline(List<String> codes, Period period, int count)
            throws IOException {
        return fetch(codes, period, count, null);
    }

    /** 拉取覆盖到指定日期（含）的全部历史 K 线 — 回填场景（如 2025-01-01 起）。 */
    public List<KLineEntry> klineSince(String code, Period period, java.time.LocalDate since)
            throws IOException {
        return fetch(List.of(code), period, 0, since).getOrDefault(code, List.of());
    }

    /**
     * 共享分页内核：新版主站仅支持 start≥0 从最早分页（每页最多 800 根）。
     * <ul>
     *   <li>{@code count>0}：分页直到累计足够后截取最近 count 根（实时/诊断深度）</li>
     *   <li>{@code since!=null}：分页直到最早日期覆盖到 since（历史回填深度）</li>
     * </ul>
     * 页间 50ms 间隔 + 单连接串行，遵守数据源限流规则（高频连接会被拒）。
     */
    private Map<String, List<KLineEntry>> fetch(List<String> codes, Period period, int count,
                                                 java.time.LocalDate since) throws IOException {
        var addr = findServer();
        Map<String, List<KLineEntry>> results = new LinkedHashMap<>();
        try (var sock = new Socket()) {
            sock.setSoTimeout((int) READ_TIMEOUT.toMillis());
            sock.connect(addr, (int) CONNECT_TIMEOUT.toMillis());
            var out = sock.getOutputStream();
            var in = sock.getInputStream();

            // Handshake — 新版单包建立连接
            out.write(MCONNECT); out.flush(); drain(in);

            int pageSize = 800;
            boolean historical = since != null;
            int maxPages = historical ? 30                       // 24000 根 ≈ 覆盖多年
                : Math.min((count + pageSize - 1) / pageSize, 20);
            for (String code : codes) {
                var all = new ArrayList<KLineEntry>();
                int start = 0;
                for (int pg = 0; pg < Math.max(maxPages, 1); pg++) {
                    out.write(buildRequest(code, period.code, start, pageSize));
                    out.flush();
                    var bars = readBars(in, period);
                    if (bars.isEmpty()) break;                  // 无更多数据
                    all.addAll(bars);
                    start += pageSize;
                    if (bars.size() < pageSize) break;          // 已到末尾
                    if (historical && !bars.getFirst().date().isAfter(since)) break;  // 已覆盖 since
                    if (!historical && all.size() >= count) break;
                    try { Thread.sleep(50); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt(); break;
                    }
                }
                results.put(code, historical
                    ? List.copyOf(all)
                    : all.size() > count
                        ? List.copyOf(all.subList(all.size() - count, all.size()))
                        : List.copyOf(all));
            }
        }
        return results;
    }

    private static byte[] buildRequest(String code, int category, int start, int count) {
        int market = code.startsWith("6") || code.startsWith("9") ? 1 : 0;
        byte[] cb = new byte[6];
        byte[] raw = code.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        System.arraycopy(raw, 0, cb, 0, Math.min(raw.length, 6));
        ByteBuffer b = ByteBuffer.allocate(38).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) 0x010C); b.putInt(0x01016408);
        b.putShort((short) 0x001C); b.putShort((short) 0x001C); b.putShort((short) 0x052D);
        b.putShort((short) market); b.put(cb); b.putShort((short) category); b.putShort((short) 1);
        b.putShort((short) start); b.putShort((short) count);
        b.putInt(0); b.putInt(0); b.putShort((short) 0);
        return b.array();
    }

    private static void drain(InputStream in) throws IOException {
        byte[] hdr = readFully(in, 16);
        ByteBuffer hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        hb.getInt(); hb.getInt(); hb.getInt();
        int zs = Short.toUnsignedInt(hb.getShort());
        if (zs > 0) readFully(in, zs);
    }

    private static List<KLineEntry> readBars(InputStream in, Period period) throws IOException {
        byte[] hdr = readFully(in, 16);
        ByteBuffer hb = ByteBuffer.wrap(hdr).order(ByteOrder.LITTLE_ENDIAN);
        hb.getInt(); hb.getInt(); hb.getInt();
        int zipSize = Short.toUnsignedInt(hb.getShort());
        int unzipSize = Short.toUnsignedInt(hb.getShort());
        byte[] body = readFully(in, zipSize);
        if (zipSize != unzipSize) {
            try {
                Inflater inf = new Inflater();
                try {
                    inf.setInput(body);
                    byte[] tmp = new byte[unzipSize];
                    int r = inf.inflate(tmp);
                    body = Arrays.copyOf(tmp, r);
                } finally {
                    inf.end(); // inflate 抛错也要释放 native 缓冲
                }
            } catch (DataFormatException e) { throw new IOException(e); }
        }
        return parseBars(body);
    }

    /**
     * Parses the decompressed bar response body.
     * Matches tdxpy's parser/std/get_security_bars.py exactly.
     */
    static List<KLineEntry> parseBars(byte[] data) {
        ByteBuffer buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        if (buf.remaining() < 2) return List.of();
        int count = Short.toUnsignedInt(buf.getShort());
        if (count == 0 || count > 800) return List.of();

        List<KLineEntry> entries = new ArrayList<>(Math.min(count, 800));
        int preDiffBase = 0;

        for (int i = 0; i < count && buf.remaining() >= 16; i++) {
            try {
                // Date: 4 bytes, YYYYMMDD integer (daily/weekly/monthly K-line)
                int zipDay = buf.getInt();
                int year  = zipDay / 10000;
                int month = (zipDay % 10000) / 100;
                int day   = zipDay % 100;

                // Prices: encoded as variable-length signed diffs (UTF-8-like)
                int priceOpenDiff  = readPrice(buf);
                int priceCloseDiff = readPrice(buf);
                int priceHighDiff  = readPrice(buf);
                int priceLowDiff   = readPrice(buf);

                // Volume + Amount: 32-bit floats (TDX 协议实为 float32，按 int32 读会得到
                // ~1.2e9 垃圾值——如 0x48835220 即 float 268946.0)
                long volume = Math.round(buf.getFloat());
                long amount = Math.round(buf.getFloat());

                // Decode diff → absolute price (×1000)
                double open  = (preDiffBase + priceOpenDiff) / 1000.0;
                priceOpenDiff += preDiffBase;
                double close = (priceOpenDiff + priceCloseDiff) / 1000.0;
                double high  = (priceOpenDiff + priceHighDiff) / 1000.0;
                double low   = (priceOpenDiff + priceLowDiff) / 1000.0;
                preDiffBase  = priceOpenDiff + priceCloseDiff;

                entries.add(new KLineEntry(
                    LocalDate.of(year, month, day),
                    bd(open), bd(high), bd(low), bd(close), volume, bd(amount)
                ));
            } catch (BufferUnderflowException e) {
                LOG.warn("parseBars truncated at entry {}/{} after {} bars", i, count, entries.size());
                break;
            }
        }
        return List.copyOf(entries);
    }

    /**
     * TDX variable-length signed integer encoding (UTF-8-like).
     * Matches tdxpy.helper.get_price exactly.
     */
    private static int readPrice(ByteBuffer data) {
        int bdata = data.get() & 0xFF;
        int intData = bdata & 0x3F;
        boolean sign = (bdata & 0x40) != 0;
        int posByte = 6;

        if ((bdata & 0x80) != 0) {
            while (true) {
                bdata = data.get() & 0xFF;
                intData += (bdata & 0x7F) << posByte;
                posByte += 7;
                if ((bdata & 0x80) == 0) break;
            }
        }
        return sign ? -intData : intData;
    }

    private static BigDecimal bd(double v) {
        // Locale.ROOT — 默认 Locale 在小数逗号语言区产出 "1,23" → 每根 bar NumberFormatException
        return new BigDecimal(String.format(java.util.Locale.ROOT, "%.2f", v));
    }
    private static BigDecimal bd(long v)   { return new BigDecimal(v); }

    private static byte[] readFully(InputStream in, int len) throws IOException {
        byte[] b = new byte[len]; int off = 0;
        while (off < len) { int n = in.read(b, off, len-off); if (n<0) throw new EOFException(); off += n; }
        return b;
    }

    private static byte[] hexToBytes(String hex) {
        hex = hex.replaceAll("\\s", "");
        byte[] b = new byte[hex.length()/2];
        for (int i=0;i<b.length;i++) b[i] = (byte) Integer.parseInt(hex.substring(i*2,i*2+2), 16);
        return b;
    }

    private InetSocketAddress findServer() throws IOException {
        List<IOException> es = new ArrayList<>();
        // 随机起点轮转（遵守数据源限流规则）：固定从列表头开始会让连续请求
        // 集中在头部服务器，触发连接频率限制（2003 拒绝）。
        int start = new java.util.Random().nextInt(SERVERS.length);
        for (int i = 0; i < SERVERS.length; i++) {
            String[] s = SERVERS[(start + i) % SERVERS.length];
            var addr = new InetSocketAddress(s[0], PORT);
            try {
                // 一阶段：TCP 握手探测（快速粗筛）
                try (var sk = new Socket()) { sk.connect(addr, (int) CONNECT_TIMEOUT.toMillis()); }
            } catch (IOException e) { es.add(e); continue; }

            // 二阶段：真实取数验活（握手通过 ≠ 能取数，坏服务器回空 body）
            try {
                if (validateServer(addr)) return addr;
            } catch (Exception e) {
                LOG.debug("mootdx validate failed for {}: {}", s[0], e.getMessage());
                es.add(new IOException(s[0] + " validate failed: " + e.getMessage()));
            }
        }
        throw new IOException("All mootdx servers unreachable: " + es);
    }

    /**
     * 验活：用候选服务器真实拉一根 K 线，确认返回非空。
     * 对应 a-stock-data #43 的 _validate()：TCP 握手成功 ≠ 能取数。
     */
    private boolean validateServer(InetSocketAddress addr) {
        try (var sock = new Socket()) {
            sock.setSoTimeout((int) READ_TIMEOUT.toMillis());
            sock.connect(addr, (int) CONNECT_TIMEOUT.toMillis());
            var out = sock.getOutputStream();
            var in = sock.getInputStream();

            // Handshake — 新版单包建立连接
            out.write(MCONNECT); out.flush(); drain(in);

            // 用 000001 (上证指数) 拉一根日 K 线验证
            out.write(buildRequest("000001", Period.DAILY.code, 0, 1));
            out.flush();
            var bars = readBars(in, Period.DAILY);

            return bars != null && !bars.isEmpty();
        } catch (Exception e) {
            LOG.debug("mootdx validate failed for {}: {}", addr, e.getMessage());
            return false;
        }
    }
}
