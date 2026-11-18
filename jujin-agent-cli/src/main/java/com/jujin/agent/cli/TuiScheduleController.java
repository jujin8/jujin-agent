package com.jujin.agent.cli;

import org.jline.terminal.Terminal;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * TUI 的定时任务视图：列表、暂停/恢复/手动运行、运行历史、补全缓存刷新。
 *
 * <p>从 {@link TuiMain} 抽出；命令分发只负责把参数交进来。
 */
final class TuiScheduleController {

    private final TuiMain owner;

    TuiScheduleController(TuiMain owner) {
        this.owner = owner;
    }

    void resumeSchedule(Terminal t, String scheduleId) {
        if (scheduleId.isBlank()) {
            t.writer().println("用法：/sched resume <scheduleId>（ID 见 /sched 列表）");
            t.writer().flush();
            return;
        }
        try {
            var req = owner.request("/api/schedules/" + TuiMain.encode(scheduleId) + "/resume")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            boolean resumed = resp.statusCode() / 100 == 2
                && resp.body() != null && resp.body().contains("\"resumed\":true");
            if (resumed) {
                t.writer().println("✓ 已恢复定时任务 " + scheduleId);
            } else if (resp.statusCode() == 404) {
                t.writer().println("✗ 未找到定时任务 " + scheduleId);
            } else {
                t.writer().println("✗ 恢复失败：HTTP " + resp.statusCode());
            }
        } catch (Exception e) {
            t.writer().println("✗ 恢复失败：" + e.getMessage());
        }
        t.writer().flush();
    }

    void pauseSchedule(Terminal t, String scheduleId) {
        if (scheduleId == null || scheduleId.isBlank()) {
            t.writer().println("用法：/sched pause <scheduleId>");
            t.writer().flush();
            return;
        }
        try {
            var req = owner.request("/api/schedules/" + TuiMain.encode(scheduleId) + "/pause")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            if (resp.statusCode() / 100 == 2
                    && resp.body() != null && resp.body().contains("\"paused\":true")) {
                t.writer().println("⏸ 已暂停定时任务 " + scheduleId);
            } else if (resp.statusCode() == 404) {
                t.writer().println("✗ 未找到定时任务 " + scheduleId);
            } else {
                t.writer().println("✗ 暂停失败：HTTP " + resp.statusCode());
            }
        } catch (Exception e) {
            t.writer().println("✗ 暂停失败：" + e.getMessage());
        }
        t.writer().flush();
    }

    void runSchedule(Terminal t, String scheduleId) {
        if (scheduleId == null || scheduleId.isBlank()) {
            t.writer().println("用法：/sched run <scheduleId>（ID 见 /sched 列表）");
            t.writer().flush();
            return;
        }
        try {
            var req = owner.request("/api/schedules/" + TuiMain.encode(scheduleId) + "/run")
                .timeout(Duration.ofSeconds(10))
                .POST(HttpRequest.BodyPublishers.noBody()).build();
            var resp = owner.http.send(req, HttpResponse.BodyHandlers.ofString());
            String body = resp.body() == null ? "" : resp.body();
            if (resp.statusCode() / 100 == 2) {
                t.writer().println("▶ 已提交手动运行 " + scheduleId
                    + "；结果会写入 /sched runs " + scheduleId);
            } else if (resp.statusCode() == 409) {
                t.writer().println("! 任务已在手动运行，未重复提交");
            } else {
                t.writer().println("✗ 运行失败：HTTP " + resp.statusCode()
                    + " " + TuiMain.oneLine(body));
            }
        } catch (Exception e) {
            t.writer().println("✗ 运行失败：" + e.getMessage());
        }
        t.writer().flush();
    }

    void printSchedules(Terminal t) {
        String body = owner.get("/api/schedules");
        var ids = TuiCompleter.scheduleIds(body);
        if (ids != null) owner.completer().updateSchedules(ids);
        for (String line : TuiPanels.schedules(body)) {
            t.writer().println(line);
        }
        t.writer().flush();
    }

    /** 刷新动态补全缓存：解析失败时保留旧缓存，不能因为一次 500 清空可用 id。 */
    void refreshCompletionIds() {
        var sessions = TuiCompleter.sessionIds(owner.get("/api/sessions"));
        if (sessions != null) {
            owner.completer().updateSessions(sessions);
            owner.completer().addSession(owner.sessionId());
        }
        var schedules = TuiCompleter.scheduleIds(owner.get("/api/schedules"));
        if (schedules != null) owner.completer().updateSchedules(schedules);
    }

    void printScheduleRuns(Terminal t, String scheduleId) {
        if (scheduleId == null || scheduleId.isBlank()) {
            t.writer().println("用法：/sched runs <scheduleId>（ID 见 /sched 列表）");
            t.writer().flush();
            return;
        }
        for (String line : TuiPanels.scheduleRuns(
                owner.get("/api/schedules/" + TuiMain.encode(scheduleId) + "/runs"))) {
            t.writer().println(line);
        }
        t.writer().flush();
    }
}
