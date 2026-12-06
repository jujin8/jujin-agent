package com.jujin.agent.market.port;

import java.time.LocalDate;

/** 公告/新闻回填能力；实现可本地跑批或云端 worker。 */
public interface EventBackfillPort {

    Progress status();

    Progress start(Options options);

    record Options(LocalDate from, LocalDate to,
                   boolean announcements, boolean news, int newsLimit) {}

    record Progress(boolean running, String phase, int percent, String message,
                    LocalDate from, LocalDate to, int done, int total,
                    String updatedAt) {}
}
