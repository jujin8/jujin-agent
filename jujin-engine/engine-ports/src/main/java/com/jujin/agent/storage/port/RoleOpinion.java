package com.jujin.agent.storage.port;

import java.time.LocalDate;

/** 一个角色在某次诊断里的立场（`stance` 归一成 BULLISH / BEARISH / NEUTRAL）。 */
public record RoleOpinion(LocalDate asOf, String market, String ticker,
                          String role, String stance, String summary) {}
