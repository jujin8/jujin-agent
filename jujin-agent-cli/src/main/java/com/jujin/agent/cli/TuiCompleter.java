package com.jujin.agent.cli;

import org.jline.reader.Completer;
import org.jline.reader.LineReader;
import org.jline.reader.ParsedLine;
import org.jline.reader.Candidate;

import java.util.ArrayList;
import java.util.List;

/**
 * 命令补全：只补**稳定的命令词**，不在这里发网络请求。
 *
 * <p>补全发生在输入线程；如果每次按 Tab 都去查会话列表，离线或接口慢时会卡住输入。
 * 动态 id 仍由用户从 /sessions、/sched 等面板复制。
 */
public final class TuiCompleter implements Completer {

    private static final List<String> COMMANDS = List.of(
        "/quit", "/exit", "/q", "/help", "/?", "/clear", "/sessions",
        "/approvals", "/approve", "/deny", "/questions", "/use", "/new",
        "/brief", "/diag", "/bt", "/stop", "/continue", "/report", "/accuracy",
        "/backfill", "/calibrate", "/export", "/audit", "/model", "/data",
        "/status", "/history", "/run", "/run-cancel", "/watch", "/rewind", "/sched");

    @Override
    public void complete(LineReader reader, ParsedLine line, List<Candidate> candidates) {
        String before = line.line().substring(0, Math.min(line.cursor(), line.line().length()));
        for (String s : suggestions(before)) candidates.add(new Candidate(s));
    }

    /** 纯函数：返回应插入的候选词，便于无 TTY 测试。 */
    static List<String> suggestions(String beforeCursor) {
        if (beforeCursor == null || !beforeCursor.startsWith("/")) return List.of();
        String line = beforeCursor;
        int space = line.indexOf(' ');
        if (space < 0) {
            var out = new ArrayList<String>();
            for (String command : COMMANDS) {
                if (command.startsWith(line)) out.add(command);
            }
            return out;
        }
        String command = line.substring(0, space);
        String tail = line.substring(space + 1);
        String prefix = tail;
        // 已有完整的一个子命令参数时，不再对下一个参数瞎猜。
        if (prefix.contains(" ")) return List.of();
        String[] options = switch (command) {
            case "/diag" -> new String[]{"light", "full", "agent"};
            case "/approvals", "/approve", "/deny" ->
                new String[]{"approve", "deny", "approve-all", "all"};
            case "/questions" -> new String[]{"answer", "withdraw"};
            case "/sched" -> new String[]{"resume", "pause", "run", "runs"};
            default -> new String[0];
        };
        var out = new ArrayList<String>();
        for (String option : options) {
            // 已经输完整就不再补同一个词。
            if (option.startsWith(prefix) && !option.equals(prefix)) out.add(option);
        }
        return out;
    }
}
