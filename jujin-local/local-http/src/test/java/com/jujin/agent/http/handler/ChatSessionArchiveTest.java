package com.jujin.agent.http.handler;

import com.jujin.agent.http.handlers.analysis.*;
import com.jujin.agent.http.handlers.market.*;
import com.jujin.agent.http.handlers.metrics.*;
import com.jujin.agent.http.handlers.content.*;
import com.jujin.agent.http.handlers.profile.*;
import com.jujin.agent.http.handlers.ledger.*;
import com.jujin.agent.http.handlers.runtime.*;
import com.jujin.agent.local.http.handler.*;

import com.jujin.agent.local.storage.account.AccountStore;
import com.jujin.agent.runtime.identity.RequestAccount;
import com.jujin.agent.runtime.identity.RequestContext;
import com.jujin.agent.session.SessionRecorder;
import com.jujin.agent.local.adapters.session.FileSessionRepository;
import com.jujin.agent.session.SessionStore;
import com.jujin.agent.http.support.RequestAccounts;
import com.jujin.freeway.commons.json.JsonUtils;
import com.jujin.freeway.http.HttpExchange;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** 会话“删除”实际是归档：默认历史不可见、数据仍在、运行中拒绝归档。 */
class ChatSessionArchiveTest {

    private static final String ACC = "local";

    private static RequestAccounts accounts(Path dir) {
        return new RequestAccounts(new AccountStore(dir));
    }

    private static void call(com.jujin.freeway.http.route.RouteHandler h, FakeCtx ctx)
            throws Exception {
        RequestContext.call(RequestAccount.local(ACC), () -> {
            h.handle(ctx.proxy());
            return null;
        });
    }

    @Test
    void archivedSessionIsHiddenFromHistoryUnlessRequested(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        new SessionRecorder(store, ACC, "visible", null, "t_hist").message("user", "留下");
        new SessionRecorder(store, ACC, "archived", null).message("user", "归档");
        store.setVisible(ACC, "archived", false);

        var handler = new ChatHandlers.GetHistory(store, accounts(dir));
        var normal = new FakeCtx();
        call(handler, normal);
        assertTrue(normal.json.contains("visible"), normal.json);
        assertTrue(normal.json.contains("\"turnId\":\"t_hist\""),
            "历史消息必须带回 turnId: " + normal.json);
        assertFalse(normal.json.contains("\"sessionId\":\"archived\""),
            "归档会话默认不能出现在普通历史: " + normal.json);

        var all = new FakeCtx();
        all.query.put("includeArchived", "true");
        call(handler, all);
        assertTrue(all.json.contains("archived"), all.json);
    }

    /** 历史 API 必须告诉前端“回退到哪里、隐藏了多少”，否则页面无法显示回退横幅。 */
    @Test
    void historyReportsRewindMetadata(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        var rec = new SessionRecorder(store, ACC, "rewound", null, "t_keep");
        rec.message("user", "保留");
        rec.message("assistant", "保留答");
        long cut = store.events(ACC, "rewound").stream()
            .filter(e -> "assistant".equals(String.valueOf(
                e.data().getOrDefault("role", "")))).findFirst().orElseThrow().seq();
        new SessionRecorder(store, ACC, "rewound", null, "t_hide").message("user", "隐藏");
        new SessionRecorder(store, ACC, "rewound", null, "t_hide").message("assistant", "隐藏答");
        new SessionRecorder(store, ACC, "rewound", null).progress(
            com.jujin.agent.session.SessionRewind.EVENT_TYPE,
            Map.of("cutSeq", cut, "throughTurnId", "t_keep", "hiddenTurns", 1));

        var ctx = new FakeCtx();
        call(new ChatHandlers.GetHistory(store, accounts(dir)), ctx);

        assertTrue(ctx.json.contains("\"rewoundThroughTurnId\":\"t_keep\""), ctx.json);
        assertTrue(ctx.json.contains("\"hiddenTurns\":1"), ctx.json);
        assertTrue(ctx.json.contains("\"hiddenMessageCount\":2"), ctx.json);
        assertTrue(ctx.json.contains("\"rawMessageCount\":4"), ctx.json);
        assertEquals(2, store.messages(ACC, "rewound").size());
    }

    @Test
    void clearArchivesInsteadOfDeletingAndIsIdempotent(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        new SessionRecorder(store, ACC, "s1", null).message("user", "别删我");
        var handler = new ChatHandlers.ClearSession(store, accounts(dir));

        var first = new FakeCtx();
        first.query.put("sessionId", "s1");
        call(handler, first);
        assertEquals(200, first.status, first.json);
        assertTrue(first.json.contains("\"archived\":true"), first.json);
        assertTrue(first.json.contains("nextSessionId"), "归档后要给客户端可写的新会话 id: " + first.json);
        assertFalse(first.json.contains("\"nextSessionId\":\"s1\""), "不能原地复活 main");
        assertFalse(store.visible(ACC, "s1"), "归档后不可见");
        assertTrue(store.exists(ACC, "s1"), "归档不是物理删除");
        assertEquals(1, store.messages(ACC, "s1").size(), "消息仍在");

        var second = new FakeCtx();
        second.query.put("sessionId", "s1");
        call(handler, second);
        assertEquals(200, second.status, second.json);
        assertTrue(second.json.contains("\"alreadyArchived\":true"), second.json);
    }

    @Test
    void queuedSessionCannotBeArchived(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        new SessionRecorder(store, ACC, "queued", null).message("user", "还在排队");
        store.saveQueue(ACC, "queued", new SessionStore.SavedQueue(java.util.List.of(
            new SessionStore.QueuedItem("下一句", false, 1)), false));

        var handler = new ChatHandlers.ClearSession(store, accounts(dir));
        var ctx = new FakeCtx();
        ctx.query.put("sessionId", "queued");
        call(handler, ctx);

        assertEquals(409, ctx.status, ctx.json);
        assertTrue(ctx.json.contains("SESSION_QUEUED"), ctx.json);
        assertTrue(store.visible(ACC, "queued"), "拒绝归档时不能改可见性");
    }

    @Test
    void runningSessionCannotBeArchived(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        new SessionRecorder(store, ACC, "running", null).message("user", "还在跑");
        store.heartbeat(ACC, "running");

        var handler = new ChatHandlers.ClearSession(store, accounts(dir));
        var ctx = new FakeCtx();
        ctx.query.put("sessionId", "running");
        call(handler, ctx);

        assertEquals(409, ctx.status, ctx.json);
        assertTrue(ctx.json.contains("SESSION_RUNNING"), ctx.json);
        assertTrue(store.visible(ACC, "running"), "拒绝归档时不能偷偷改可见性");
    }


    @Test
    void archiveClearsSessionApprovalGrants(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        new SessionRecorder(store, ACC, "s-grant", null).message("user", "授权后归档");
        var grants = new com.jujin.agent.effects.ApprovalGrants();
        var key = com.jujin.agent.runtime.session.SessionKey.of(ACC, "s-grant");
        grants.grant(key, "save_report");
        assertTrue(grants.isGranted(key, "save_report"));

        var handler = new ChatHandlers.ClearSession(store, accounts(dir),
            new com.jujin.agent.harness.loop.TurnQueue(), grants);
        var ctx = new FakeCtx();
        ctx.query.put("sessionId", "s-grant");
        call(handler, ctx);

        assertEquals(200, ctx.status, ctx.json);
        assertFalse(grants.isGranted(key, "save_report"), "归档后会话级授权必须清理");
    }

    private static final class FakeCtx {
        final Map<String, String> query = new HashMap<>();
        int status;
        String json;

        HttpExchange proxy() {
            return (HttpExchange) java.lang.reflect.Proxy.newProxyInstance(
                HttpExchange.class.getClassLoader(), new Class<?>[]{HttpExchange.class},
                (p, m, a) -> switch (m.getName()) {
                    case "queryParam" -> Optional.ofNullable(query.get((String) a[0]));
                    case "sendJson" -> {
                        status = (Integer) a[0];
                        json = JsonUtils.toJson(a[1]);
                        yield null;
                    }
                    case "toString" -> "FakeCtx";
                    case "hashCode" -> System.identityHashCode(p);
                    case "equals" -> p == a[0];
                    default -> defaultValue(m.getReturnType());
                });
        }

        private static Object defaultValue(Class<?> type) {
            if (type == boolean.class) return false;
            if (type == int.class) return 0;
            if (type == long.class) return 0L;
            if (type == Optional.class) return Optional.empty();
            return null;
        }
    }
    @Test
    void archivedSessionCanBeRestored(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        new SessionRecorder(store, ACC, "restore-me", null).message("user", "回来");
        store.setVisible(ACC, "restore-me", false);
        var handler = new ChatHandlers.RestoreSession(store, accounts(dir));

        var first = new FakeCtx();
        first.query.put("sessionId", "restore-me");
        call(handler, first);
        assertEquals(200, first.status, first.json);
        assertTrue(first.json.contains("\"restored\":true"), first.json);
        assertTrue(store.visible(ACC, "restore-me"), "恢复后应重新出现在普通历史里");
        assertEquals(1, store.messages(ACC, "restore-me").size(), "恢复不重写事件");

        var second = new FakeCtx();
        second.query.put("sessionId", "restore-me");
        call(handler, second);
        assertEquals(200, second.status, second.json);
        assertTrue(second.json.contains("\"alreadyVisible\":true"), second.json);
    }

    @Test
    void restoringMissingSessionIs404(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        var ctx = new FakeCtx();
        ctx.query.put("sessionId", "missing");
        call(new ChatHandlers.RestoreSession(store, accounts(dir)), ctx);
        assertEquals(404, ctx.status, ctx.json);
        assertTrue(ctx.json.contains("SESSION_NOT_FOUND"), ctx.json);
    }


    @Test
    void archivedSessionCanBePermanentlyDeletedWithConfirmation(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        new SessionRecorder(store, ACC, "purge-me", null).message("user", "彻底删除");
        store.setVisible(ACC, "purge-me", false);
        var grants = new com.jujin.agent.effects.ApprovalGrants();
        var steer = new com.jujin.agent.harness.loop.SteerMailbox();
        var key = com.jujin.agent.runtime.session.SessionKey.of(ACC, "purge-me");
        grants.grant(key, "save_report");
        steer.offer(key, "残留插话");

        var handler = new ChatHandlers.PermanentDeleteSession(store, accounts(dir), grants, steer);
        var ctx = new FakeCtx();
        ctx.query.put("sessionId", "purge-me");
        ctx.query.put("confirm", "true");
        call(handler, ctx);

        assertEquals(200, ctx.status, ctx.json);
        assertTrue(ctx.json.contains("\"purged\":true"), ctx.json);
        assertFalse(store.exists(ACC, "purge-me"), "永久删除后事件文件不存在");
        assertTrue(grants.granted(key).isEmpty(), "会话级授权也要清");
        assertEquals(0, steer.size(key), "残留插话也要清");
    }

    @Test
    void permanentDeleteRequiresConfirmAndArchivedState(@TempDir Path dir) throws Exception {
        var store = new SessionStore(new FileSessionRepository(dir));
        new SessionRecorder(store, ACC, "visible", null).message("user", "还在");
        var grants = new com.jujin.agent.effects.ApprovalGrants();
        var steer = new com.jujin.agent.harness.loop.SteerMailbox();
        var handler = new ChatHandlers.PermanentDeleteSession(store, accounts(dir), grants, steer);

        var noConfirm = new FakeCtx();
        noConfirm.query.put("sessionId", "visible");
        call(handler, noConfirm);
        assertEquals(400, noConfirm.status, noConfirm.json);
        assertTrue(store.exists(ACC, "visible"), "缺少确认不能删");

        var notArchived = new FakeCtx();
        notArchived.query.put("sessionId", "visible");
        notArchived.query.put("confirm", "true");
        call(handler, notArchived);
        assertEquals(409, notArchived.status, notArchived.json);
        assertTrue(notArchived.json.contains("SESSION_NOT_ARCHIVED"), notArchived.json);
        assertTrue(store.exists(ACC, "visible"));
    }


}
