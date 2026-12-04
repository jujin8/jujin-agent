package com.jujin.agent.quant.contract;


/** Intent 里的候选之一 — 语义见 Intent。 */
public record BuyCandidate(StockScore score, String tag, EntryMode mode) {}
