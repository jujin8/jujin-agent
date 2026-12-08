package com.jujin.agent.cloud.store.market;

/** Stable dataset/ingest identifiers shared by runtime stores and offline importers. */
public final class CloudDatasets {

    public static final String BARS = "quote.bars";
    public static final String ADJ_FACTOR = "quote.adj_factor";
    public static final String DAILY_UNIVERSE = "quote.daily_universe";

    public static final String NEWS = "reference.news";
    public static final String ANNOUNCEMENTS = "reference.announcements";
    public static final String VALUATION = "reference.valuation";
    public static final String MARGIN = "reference.margin";
    public static final String FUNDFLOW = "reference.fundflow";
    public static final String CONSENSUS = "reference.consensus";
    public static final String SECTOR_SNAPSHOT = "reference.sector_snapshot";
    public static final String SECTOR_HEAT = "reference.sector_heat";
    public static final String FIN_DATA = "reference.fin_data";

    private CloudDatasets() {}
}
