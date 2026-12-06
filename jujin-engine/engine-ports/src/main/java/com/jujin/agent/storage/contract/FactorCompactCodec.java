package com.jujin.agent.storage.contract;

import java.io.ByteArrayOutputStream;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * 因子/技术指标的紧凑二进制编解码（payload v1）。
 *
 * <h2>格式</h2>
 * <pre>
 *   byte    magic      0xF1
 *   byte    version    1
 *   varint  maxId      （0 表示空 map；id 从 1 起）
 *   byte[]  bitmap     ceil(maxId/8) 字节，第 (id-1) 位表示该 id 是否有值
 *   varint  values     按 id 升序：zigzag(scaled)，scaled = round(value × 1_000_000)
 * </pre>
 *
 * <p><b>为什么是整数 id 而不是名字</b>：40+ 个因子名每行重复一次，百万行就是几十 MB 的
 * 纯噪声；名称到 id 的映射由 {@link FactorKeyCatalog} 持久化在 factor.db 里。
 *
 * <p><b>为什么 6 位小数</b>：与旧 JSON 的 {@code %.6f} 完全同口径 —— 迁移比对时
 * 解码值与旧值必须逐位相等，否则"迁移成功"只是看起来成功。
 *
 * <p><b>非法值必须显式失败</b>：NaN/Inf 或超出安全范围的值不能像旧 JSON 那样
 * 静默丢掉（旧实现 WARN 后跳过），否则 v2 行会比 JSON 行少因子而不报错。
 */
public final class FactorCompactCodec {

    /** payload 魔数（'F' | 0x80，避免与其它二进制格式混淆）。 */
    static final int MAGIC = 0xF1;

    /** 编码版本；不兼容变更时递增。 */
    public static final int FORMAT_VERSION = 1;

    /** 定点小数位数。 */
    static final int SCALE = 1_000_000;

    /** 允许的最大 |scaled|（9e12 → 原值 9e6），远超任何因子量级。 */
    static final long MAX_ABS_SCALED = 9_000_000_000_000L;

    /** id 上限：位图按 id 分配，防止损坏 payload 触发超大分配。 */
    static final int MAX_ID = 1_000_000;

    private FactorCompactCodec() {}

    /**
     * 编码 id → 值。
     *
     * @throws IllegalArgumentException 任一 id &lt; 1、值为 null/非有限、或超出安全范围
     */
    public static byte[] encode(Map<Integer, Double> valuesById) {
        var sorted = new TreeMap<Integer, Double>();
        if (valuesById != null) {
            for (var e : valuesById.entrySet()) {
                Integer id = e.getKey();
                if (id == null || id < 1) {
                    throw new IllegalArgumentException("因子 id 必须 >= 1（收到 " + id + "）");
                }
                if (id > MAX_ID) {
                    throw new IllegalArgumentException("因子 id 超出上限 " + MAX_ID + "（收到 " + id + "）");
                }
                Double v = e.getValue();
                sorted.put(id, v == null ? Double.NaN : v);
            }
        }

        var out = new ByteArrayOutputStream(8 + sorted.size() * 2);
        out.write(MAGIC);
        out.write(FORMAT_VERSION);

        int maxId = sorted.isEmpty() ? 0 : sorted.lastKey();
        writeVarint(out, maxId);

        int bitmapBytes = (maxId + 7) / 8;   // id 1..maxId 对应第 0..maxId-1 位；空 map 为 0 字节
        byte[] bitmap = new byte[bitmapBytes];
        for (Integer id : sorted.keySet()) {
            int bit = id - 1;
            bitmap[bit >>> 3] |= (byte) (1 << (bit & 7));
        }
        out.write(bitmap, 0, bitmap.length);

        for (var e : sorted.entrySet()) {
            int id = e.getKey();
            double v = e.getValue();   // null 已在上方归一为 NaN
            if (!Double.isFinite(v)) {
                throw new IllegalArgumentException("因子 id=" + id + " 的值非有限（" + v
                    + "）：拒绝编码，避免静默丢因子");
            }
            long scaled = Math.round(v * SCALE);
            if (Math.abs(scaled) > MAX_ABS_SCALED) {
                throw new IllegalArgumentException("因子 id=" + id + " 的值 " + v
                    + " 超出安全范围（|value×1e6| > " + MAX_ABS_SCALED + "）");
            }
            writeVarint(out, zigzag(scaled));
        }
        return out.toByteArray();
    }

    /**
     * 解码 payload。
     *
     * @throws IllegalArgumentException 非 v1 payload / 位图或 varint 损坏 / 尾部多余字节
     */
    public static Map<Integer, Double> decode(byte[] payload) {
        if (payload == null || payload.length < 3) {
            throw new IllegalArgumentException("因子 payload 太短（" + (payload == null ? 0 : payload.length) + " 字节）");
        }
        int pos = 0;
        int magic = payload[pos++] & 0xFF;
        if (magic != MAGIC) {
            throw new IllegalArgumentException("因子 payload 魔数不符（0x"
                + Integer.toHexString(magic) + "）");
        }
        int version = payload[pos++] & 0xFF;
        if (version != FORMAT_VERSION) {
            throw new IllegalArgumentException("不支持的因子 payload 版本 " + version
                + "（当前 " + FORMAT_VERSION + "）");
        }

        var cursor = new Cursor(pos);
        long maxIdRaw = readVarint(payload, cursor);
        pos = cursor.pos;
        if (maxIdRaw < 0 || maxIdRaw > MAX_ID) {
            throw new IllegalArgumentException("因子 payload 的 id 数量越界: " + maxIdRaw);
        }
        int maxId = (int) maxIdRaw;
        int bitmapBytes = (maxId + 7) / 8;
        if (pos + bitmapBytes > payload.length) {
            throw new IllegalArgumentException("因子 payload 位图被截断");
        }
        int bitmapStart = pos;
        pos += bitmapBytes;

        var result = new HashMap<Integer, Double>();
        for (int id = 1; id <= maxId; id++) {
            int bitIndex = id - 1;
            int bit = (payload[bitmapStart + (bitIndex >>> 3)] >> (bitIndex & 7)) & 1;
            if (bit == 0) continue;
            var valueCursor = new Cursor(pos);
            long raw = readVarint(payload, valueCursor);
            pos = valueCursor.pos;
            result.put(id, unzigzag(raw) / (double) SCALE);
        }
        if (pos != payload.length) {
            throw new IllegalArgumentException("因子 payload 尾部有 " + (payload.length - pos)
                + " 个多余字节（位图与实际值数量不一致）");
        }
        return result;
    }

    // ── varint (LEB128) ─────────────────────────────────────────

    /** 读取游标（不用静态字段：同一个 store 会被多线程并发解码）。 */
    private static final class Cursor {
        int pos;
        Cursor(int pos) { this.pos = pos; }
    }

    private static void writeVarint(ByteArrayOutputStream out, long value) {
        long v = value;
        while ((v & ~0x7FL) != 0) {
            out.write((int) ((v & 0x7F) | 0x80));
            v >>>= 7;
        }
        out.write((int) v);
    }

    private static long readVarint(byte[] buf, Cursor cursor) {
        long result = 0;
        int shift = 0;
        while (true) {
            if (cursor.pos >= buf.length) {
                throw new IllegalArgumentException("因子 payload 的 varint 被截断");
            }
            int b = buf[cursor.pos++] & 0xFF;
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) break;
            shift += 7;
            if (shift > 63) throw new IllegalArgumentException("因子 payload 的 varint 溢出");
        }
        return result;
    }

    /**
     * 按**存储精度**比较两个因子 map：值相同且每个值 round(v×1e6) 相等。
     *
     * <p>旧 JSON 里可能有过高精度的值（技术指标 RSI 常带十多位小数），v2 只存 6 位；
     * 校验必须按同一精度比，否则"编码正确"也会被判成不一致。
     */
    public static boolean sameAtStoragePrecision(Map<String, Double> a, Map<String, Double> b) {
        if (a == null || b == null) return a == b;
        if (!a.keySet().equals(b.keySet())) return false;
        for (var e : a.entrySet()) {
            Double other = b.get(e.getKey());
            if (other == null) return false;
            double x = e.getValue() == null ? Double.NaN : e.getValue();
            double y = other;
            if (!Double.isFinite(x) || !Double.isFinite(y)) return x == y;
            if (Math.round(x * SCALE) != Math.round(y * SCALE)) return false;
        }
        return true;
    }

    private static long zigzag(long v) {
        return (v << 1) ^ (v >> 63);
    }

    private static long unzigzag(long n) {
        return (n >>> 1) ^ -(n & 1L);
    }
}
