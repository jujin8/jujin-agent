package com.jujin.agent.local.storage.db;

import com.jujin.agent.storage.contract.FactorCompactCodec;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 紧凑 payload：位图 + zigzag varint，6 位小数；非法值必须显式失败。 */
class FactorCompactCodecTest {

    @Test
    void emptyMapRoundTrips() {
        byte[] payload = FactorCompactCodec.encode(Map.of());
        assertEquals(3, payload.length, "magic + version + varint(0)");
        assertEquals(Map.of(), FactorCompactCodec.decode(payload));
    }

    @Test
    void sixDecimalsSurviveRoundTrip() {
        var in = new LinkedHashMap<Integer, Double>();
        in.put(1, 12.345678);
        in.put(2, -0.000001);
        in.put(3, 0.0);
        in.put(7, 100.123456);
        var out = FactorCompactCodec.decode(FactorCompactCodec.encode(in));

        assertEquals(in.size(), out.size());
        for (var e : in.entrySet()) {
            assertEquals(e.getValue(), out.get(e.getKey()), 0.0,
                "id=" + e.getKey() + " 必须逐位一致（编码是 round×1e6）");
        }
    }

    @Test
    void unorderedIdsEncodeInAscendingOrder() {
        var in = Map.of(9, 9.0, 2, 2.0, 5, 5.0);
        var out = FactorCompactCodec.decode(FactorCompactCodec.encode(in));
        assertEquals(Map.of(2, 2.0, 5, 5.0, 9, 9.0), out);
    }

    @Test
    void unknownIdsRoundTrip() {
        // catalog 里没有的 id 也能编码/解码 —— 名称映射是上层（FactorKeyCatalog）的事
        var out = FactorCompactCodec.decode(FactorCompactCodec.encode(Map.of(999_999, 1.5)));
        assertEquals(1.5, out.get(999_999), 0.0);
    }

    @Test
    void rejectsNonFiniteValues() {
        assertThrows(IllegalArgumentException.class,
            () -> FactorCompactCodec.encode(Map.of(1, Double.NaN)));
        assertThrows(IllegalArgumentException.class,
            () -> FactorCompactCodec.encode(Map.of(1, Double.POSITIVE_INFINITY)));
        assertThrows(IllegalArgumentException.class,
            () -> FactorCompactCodec.encode(Map.of(1, Double.NEGATIVE_INFINITY)));
    }

    @Test
    void rejectsOutOfSafeRange() {
        assertThrows(IllegalArgumentException.class,
            () -> FactorCompactCodec.encode(Map.of(1, 9_000_001.0)),
            "|value×1e6| 超过 9e12 必须拒绝");
    }

    @Test
    void rejectsInvalidIds() {
        assertThrows(IllegalArgumentException.class,
            () -> FactorCompactCodec.encode(Map.of(0, 1.0)));
        assertThrows(IllegalArgumentException.class,
            () -> FactorCompactCodec.encode(Map.of(-3, 1.0)));
    }

    @Test
    void rejectsCorruptPayloads() {
        byte[] good = FactorCompactCodec.encode(Map.of(1, 1.0));

        assertThrows(IllegalArgumentException.class, () -> FactorCompactCodec.decode(null));
        assertThrows(IllegalArgumentException.class, () -> FactorCompactCodec.decode(new byte[0]));

        byte[] badMagic = good.clone();
        badMagic[0] = 0x00;
        assertThrows(IllegalArgumentException.class, () -> FactorCompactCodec.decode(badMagic));

        byte[] badVersion = good.clone();
        badVersion[1] = 9;
        assertThrows(IllegalArgumentException.class, () -> FactorCompactCodec.decode(badVersion));

        byte[] truncated = new byte[good.length - 1];
        System.arraycopy(good, 0, truncated, 0, truncated.length);
        assertThrows(IllegalArgumentException.class, () -> FactorCompactCodec.decode(truncated));

        byte[] trailing = new byte[good.length + 1];
        System.arraycopy(good, 0, trailing, 0, good.length);
        assertThrows(IllegalArgumentException.class, () -> FactorCompactCodec.decode(trailing));
    }
}
