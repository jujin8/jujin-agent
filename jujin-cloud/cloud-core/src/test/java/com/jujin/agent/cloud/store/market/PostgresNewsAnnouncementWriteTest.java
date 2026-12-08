package com.jujin.agent.cloud.store.market;

import com.jujin.agent.cloud.store.CloudDatabase;

import com.jujin.agent.cloud.PostgresTestSupport;
import com.jujin.agent.storage.model.Announcement;
import com.jujin.agent.storage.model.NewsArticle;
import com.jujin.freeway.commons.coercion.CoercerDefault;
import com.jujin.freeway.ioc.symbol.SymbolProvider;
import com.jujin.freeway.ioc.symbol.SymbolSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class PostgresNewsAnnouncementWriteTest {

    private CloudDatabase db;
    private PostgresNewsStore news;
    private PostgresAnnouncementStore announcements;

    @BeforeEach
    void setUp() {
        PostgresTestSupport.configure();
        db = new CloudDatabase(SymbolSource.of(new CoercerDefault(),
            SymbolProvider.systemProperties()));
        var versions = new CloudDataVersionStore(db);
        news = new PostgresNewsStore(db, versions);
        announcements = new PostgresAnnouncementStore(db, versions);
    }

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.db().execute("DELETE FROM cloud_data_version WHERE dataset IN (?, ?)",
                CloudDatasets.NEWS, CloudDatasets.ANNOUNCEMENTS);
            db.db().execute("DELETE FROM cloud_data_ingest WHERE source LIKE 'live:%'");
            db.db().execute("DELETE FROM cloud_news");
            db.db().execute("DELETE FROM cloud_announcements");
            db.close();
        }
        PostgresTestSupport.clear();
    }

    @Test
    void onlineNewsAndAnnouncementsBecomeImmediatelyReadable() {
        var d = LocalDate.parse("2026-11-03");
        news.append("600519", List.of(new NewsArticle(
            "茅台新闻", "新闻正文", "eastmoney", d, "https://x/news/1")), d);
        assertEquals(1, news.queryAll("600519").size());
        assertEquals(d, news.latestDate("600519").orElseThrow());

        announcements.append("600519", List.of(new Announcement(
            "a1", "600519", "贵州茅台", "分红公告", "分红", d,
            "https://x/finalpage/2026-11-03/a.pdf")), d);
        var recent = announcements.recent("600519", d.minusDays(1), d.plusDays(1));
        assertEquals(1, recent.size());
        assertEquals(d, recent.getFirst().date());
        assertEquals("分红", recent.getFirst().type());
    }
}
