package com.jujin.agent.cli;

import com.jujin.freeway.commons.json.JsonUtils;
import org.jline.reader.Candidate;
import org.jline.reader.Completer;
import org.jline.reader.LineReader;
import org.jline.reader.ParsedLine;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 命令补全：静态命令词 + **后台缓存的动态 id**。
 *
 * <p>补全发生在输入线程，这里永不发网络请求：会话/定时任务 id 由 {@link TuiMain}
 * 在启动时和 `/sessions`、`/sched` 刷新后写入缓存；接口慢或离线时最多补不出新 id，
 * 不会卡住输入。
 */
public final class TuiCompleter implements Completer {

    private static final List<String> COMMANDS = List.of(
        "/quit", "/exit", "/q", "/help", "/?", "/clear", "/sessions",
        "/approvals", "/approve", "/deny", "/questions", "/use", "/new",
        "/brief", "/diag", "/bt", "/stop", "/continue", "/report", "/accuracy",
        "/backfill", "/calibrate", "/export", "/audit", "/model", "/data",
        "/setup", "/data-backfill",
        "/status", "/history", "/run", "/run-cancel", "/watch", "/rewind", "/sched");

    private static final List<String> SCHEDULE_ID_COMMANDS =
        List.of("resume", "pause", "run", "runs");

    private volatile List<String> sessionIds = List.of();
    private volatile List<String> scheduleIds = List.of();

    @Override
    public void complete(LineReader reader, ParsedLine line, List<Candidate> candidates) {
        String before = line.line().substring(0, Math.min(line.cursor(), line.line().length()));
        for (String s : completions(before)) candidates.add(new Candidate(s));
    }

    /** 用一次 `/api/sessions` 的结果整体替换会话缓存。 */
    public void updateSessions(Collection<String> ids) {
        sessionIds = normalize(ids);
    }

    /** 用一次 `/api/schedules` 的结果整体替换定时任务缓存。 */
    public void updateSchedules(Collection<String> ids) {
        scheduleIds = normalize(ids);
    }

    /** 当前会话即使还没落盘，也要能补出来。 */
    public void addSession(String id) {
        if (id == null || id.isBlank()) return;
        var next = new LinkedHashSet<>(sessionIds);
        next.add(id);
        sessionIds = List.copyOf(next);
    }

    /** 实例方法：静态命令 + 当前缓存。 */
    List<String> completions(String beforeCursor) {
        return suggestions(beforeCursor, sessionIds, scheduleIds);
    }

    /** 纯函数：返回应插入的候选词，便于无 TTY 测试。 */
    static List<String> suggestions(String beforeCursor) {
        return suggestions(beforeCursor, List.of(), List.of());
    }

    static List<String> suggestions(String beforeCursor, List<String> sessions,
                                    List<String> schedules) {
        if (beforeCursor == null || !beforeCursor.startsWith("/")) return List.of();
        int space = beforeCursor.indexOf(' ');
        if (space < 0) {
            var out = new ArrayList<String>();
            for (String command : COMMANDS) {
                if (command.startsWith(beforeCursor)) out.add(command);
            }
            return out;
        }
        String command = beforeCursor.substring(0, space);
        String tail = beforeCursor.substring(space + 1);

        // /sched <子命令> <id>：第三段才是动态定时任务 id。
        if ("/sched".equals(command)) {
            int second = tail.indexOf(' ');
            if (second < 0) return options(SCHEDULE_ID_COMMANDS, tail);
            String sub = tail.substring(0, second);
            String rest = tail.substring(second + 1);
            if (rest.indexOf(' ') >= 0) return List.of();
            return SCHEDULE_ID_COMMANDS.contains(sub) ? match(schedules, rest) : List.of();
        }

        // 已有完整的一个普通参数时，不再对下一个参数瞎猜。
        if (tail.indexOf(' ') >= 0) return List.of();
        return switch (command) {
            case "/use", "/status", "/history", "/continue" -> match(sessions, tail);
            case "/diag" -> options(List.of("light", "full", "agent"), tail);
            case "/approvals", "/approve", "/deny" ->
                options(List.of("approve", "deny", "approve-all", "all"), tail);
            case "/questions" -> options(List.of("answer", "withdraw"), tail);
            case "/data-backfill" -> options(List.of("start", "stop"), tail);
            default -> List.of();
        };
    }

    /** 从 `/api/sessions` 响应里抽 id；null/空白/解析失败返回 null（调用方不要清缓存）。 */
    static List<String> sessionIds(String json) {
        return ids(json, "sessions");
    }

    /** 从 `/api/schedules` 响应里抽 id；null/空白/解析失败返回 null。 */
    static List<String> scheduleIds(String json) {
        return ids(json, "schedules");
    }

    private static List<String> ids(String json, String arrayName) {
        if (json == null || json.isBlank()) return null;
        try {
            var array = JsonUtils.parseObject(json).getArray(arrayName);
            if (array == null) return List.of();
            var out = new ArrayList<String>();
            for (int i = 0; i < array.size(); i++) {
                String id = array.getObject(i).getString("id");
                if (id != null && !id.isBlank()) out.add(id);
            }
            return List.copyOf(new LinkedHashSet<>(out));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static List<String> options(List<String> options, String prefix) {
        var out = new ArrayList<String>();
        for (String option : options) {
            // 已经输完整就不再补同一个词。
            if (option.startsWith(prefix) && !option.equals(prefix)) out.add(option);
        }
        return out;
    }

    private static List<String> match(List<String> ids, String prefix) {
        var out = new ArrayList<String>();
        for (String id : ids) {
            if (id.startsWith(prefix) && !id.equals(prefix)) out.add(id);
        }
        return out;
    }

    private static List<String> normalize(Collection<String> ids) {
        if (ids == null) return List.of();
        var out = new LinkedHashSet<String>();
        for (String id : ids) {
            if (id != null && !id.isBlank()) out.add(id);
        }
        return List.copyOf(out);
    }
}
