package com.jujin.agent.quant.contract;


/** Intent 里的候选之一 — 语义见 Intent。 */
public record SellCandidate(Position position, ExitReason reason, String detail) {}
