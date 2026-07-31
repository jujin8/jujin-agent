package com.jujin.agent.strategy;

import com.jujin.agent.data.Market;
import com.jujin.agent.data.db.KlineStore;
import java.nio.file.*;
import java.time.LocalDate;

public class CheckStale {
    public static void main(String[] args) throws Exception {
        var home = Paths.get(System.getProperty("user.home"), ".jujin-agent");
        var ks = new KlineStore(home);
        var codes = new String[]{"600068","000666","000982","301165","688802"};
        var today = LocalDate.now();
        for (String code : codes) {
            var bars = ks.query(code, Market.CN, today.minusDays(500), today);
            if (bars == null || bars.isEmpty()) {
                System.out.println(code + " 无数据"); continue;
            }
            var last = bars.get(bars.size()-1);
            var first = bars.get(Math.max(0, bars.size()-30));
            System.out.printf("%s: %d条  最新=%s C=%.2f V=%.0f  最早可见=%s%n",
                code, bars.size(), last.date(), last.close(), last.volume(), first.date());
        }
    }
}
