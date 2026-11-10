package com.jujin.agent.quant.contract;

/** Intent 里的候选之一 — 语义见 Intent。 */
public record AddCandidate(Position position, double deltaRatio, String tag) {}
