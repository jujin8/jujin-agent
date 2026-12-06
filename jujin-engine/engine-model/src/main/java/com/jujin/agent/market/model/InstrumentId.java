package com.jujin.agent.market.model;

import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * 多资产标的身份 v1。
 *
 * <p>canonical 格式：{@code v1:ASSET:VENUE:SYMBOL[:CONTRACT]}。
 * 股票/现货/FX 没有 contract；期货为 YYYYMM 或 CONT。
 */
public record InstrumentId(
    AssetClass assetClass,
    Venue venue,
    String symbol,
    String contract
) {

    private static final Pattern SYMBOL = Pattern.compile("[A-Z0-9._-]{1,32}");
    private static final Pattern CONTRACT = Pattern.compile("(CONT|\\d{6})");
    private static final String PREFIX = "v1:";

    public InstrumentId {
        assetClass = Objects.requireNonNull(assetClass, "assetClass");
        venue = Objects.requireNonNull(venue, "venue");
        symbol = normalize(symbol);
        contract = normalize(contract);
        if (!SYMBOL.matcher(symbol).matches()) {
            throw new IllegalArgumentException("非法 symbol: " + symbol);
        }
        if (contract != null) {
            if (!CONTRACT.matcher(contract).matches()) {
                throw new IllegalArgumentException("非法 contract（需 YYYYMM 或 CONT）: " + contract);
            }
            if (assetClass != AssetClass.FUTURE) {
                throw new IllegalArgumentException(assetClass + " 不应有 contract: " + contract);
            }
        } else if (assetClass == AssetClass.FUTURE) {
            throw new IllegalArgumentException("FUTURE 必须指定 contract（YYYYMM 或 CONT）");
        }
    }

    public String canonical() {
        return PREFIX + assetClass.name() + ":" + venue.name() + ":" + symbol
            + (contract == null ? "" : ":" + contract);
    }

    public static InstrumentId parse(String value) {
        if (value == null) throw new IllegalArgumentException("instrumentId 不能为空");
        String raw = value.strip();
        if (!raw.startsWith(PREFIX)) {
            throw new IllegalArgumentException("instrumentId 必须以 " + PREFIX + " 开头: " + value);
        }
        String[] parts = raw.substring(PREFIX.length()).split(":", -1);
        if (parts.length != 3 && parts.length != 4) {
            throw new IllegalArgumentException("instrumentId 段数非法: " + value);
        }
        try {
            return new InstrumentId(
                AssetClass.valueOf(parts[0].toUpperCase(Locale.ROOT)),
                Venue.valueOf(parts[1].toUpperCase(Locale.ROOT)),
                parts[2],
                parts.length == 4 ? parts[3] : null);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("无法解析 instrumentId '" + value + "': "
                + e.getMessage(), e);
        }
    }

    @Override public String toString() {
        return canonical();
    }

    private static String normalize(String value) {
        if (value == null) return null;
        String s = value.strip().toUpperCase(Locale.ROOT);
        return s.isEmpty() ? null : s;
    }
}
