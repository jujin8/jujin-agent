package com.jujin.agent.storage.port;

import java.time.LocalDate;
import java.util.Map;

    /**
     * 单日全市场快照的并行数组矩阵 — 回测热路径主源。
     *
     * <p>与 {@link SnapshotRow} 的 Map 形态相比：无逐股票对象/Map.Entry 开销，
     * 全区间驻留内存时显著降低占用与 GC 压力。数组按 code 升序（编码时已排序），
     * 单股点查用二分 O(log n)，全市场遍历直接按索引顺序读。
     */
public record SnapshotMatrix(
        LocalDate asOf,
        String[] codes,
        byte[] flags,      // bit0 is_st / bit1 tradeable / bit2 liquid
        double[] close,
        double[] open,
        double[] high,
        double[] low,
        long[] volume,    // 手
        double[] amount) { // 万元

        public static SnapshotMatrix empty(LocalDate asOf) {
            return new SnapshotMatrix(asOf, new String[0], new byte[0],
                new double[0], new double[0], new double[0], new double[0],
                new long[0], new double[0]);
        }

        public int size() { return codes.length; }

        /** 按 code 点查（二分，要求数组按字典序升序 — 编码保证）。无此股票返回 null。 */
        public SnapshotRow get(String code) {
            int i = indexOf(code);
            if (i < 0) return null;
            return new SnapshotRow(codes[i], asOf,
                (flags[i] & 1) != 0, (flags[i] & 2) != 0, (flags[i] & 4) != 0,
                close[i], open[i], high[i], low[i], volume[i], amount[i]);
        }

        /** code → 数组下标；不存在返回负插入点。 */
        public int indexOf(String code) {
            int lo = 0, hi = codes.length - 1;
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                int cmp = codes[mid].compareTo(code);
                if (cmp < 0) lo = mid + 1;
                else if (cmp > 0) hi = mid - 1;
                else return mid;
            }
            return -(lo + 1);
        }

        /** 该日是否包含指定股票。 */
        public boolean contains(String code) {
            return indexOf(code) >= 0;
        }
    }
