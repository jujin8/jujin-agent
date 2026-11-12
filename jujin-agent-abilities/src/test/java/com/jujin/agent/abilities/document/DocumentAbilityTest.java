package com.jujin.agent.abilities.document;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.docs.InboxStore;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.agent.runtime.core.ToolStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 投喂链路：list → read → 物化 → 可被 doc_search 检索。 */
class DocumentAbilityTest {

    private static ToolRegistry reg(Path homeDir, AccountContext account) {
        var r = new ToolRegistry();
        new DocumentAbility(new InboxStore(homeDir), new DocumentStore(homeDir)).registerInto(r, account);
        return r;
    }

    @Test
    void emptyInbox_saysSo(@TempDir Path homeDir) {
        String out = reg(homeDir, AccountContext.local()).invoke("list_inbox", Map.of());
        assertTrue(out.contains("空的"), out);
    }

    @Test
    void listShowsFilesAndFlagsUnsupportedFormats(@TempDir Path homeDir) throws Exception {
        var inbox = new InboxStore(homeDir);
        inbox.put(AccountContext.LOCAL_ID, "研报.md", "内容".getBytes(StandardCharsets.UTF_8));
        inbox.put(AccountContext.LOCAL_ID, "年报.pdf", new byte[]{0x25, 0x50});

        String out = reg(homeDir, AccountContext.local()).invoke("list_inbox", Map.of());
        assertTrue(out.contains("研报.md"), out);
        assertTrue(out.contains("年报.pdf"), out);
        assertTrue(out.contains("格式暂不支持"), "不支持的要标出来: " + out);
    }

    @Test
    void readDocument_returnsTextAndMaterializes(@TempDir Path homeDir) throws Exception {
        new InboxStore(homeDir).put(AccountContext.LOCAL_ID, "研报.md",
            "# 某券商研报\n硅料价格有望见底".getBytes(StandardCharsets.UTF_8));

        var tools = reg(homeDir, AccountContext.local());
        assertEquals(ToolStatus.OK, tools.invokeResult("read_document", Map.of("name", "研报.md")).status());
        String out = tools.invoke("read_document", Map.of("name", "研报.md"));

        assertTrue(out.contains("硅料价格有望见底"), out);
        assertTrue(out.contains("字符数"), out);
        assertTrue(out.contains("来源：UPLOAD:"), "要给出可复核锚点: " + out);

        // 物化后能被本地检索找到（投喂变成资产）
        var docs = new DocumentStore(homeDir);
        var search = new com.jujin.agent.content.docs.DocSearchStore(docs);
        var r = search.search("硅料", 5, null, null, null);
        assertEquals(1, r.hits().size(), "投喂内容应进入本地语料");
    }

    /** PDF 不支持时必须明说，且**不得返回空正文**（模型会以为文件没内容）。 */
    @Test
    void readDocument_pdfExplicitAndNoEmptyBody(@TempDir Path homeDir) throws Exception {
        new InboxStore(homeDir).put(AccountContext.LOCAL_ID, "研报.pdf", new byte[]{0x25, 0x50, 0x44, 0x46});

        var r = reg(homeDir, AccountContext.local());
        assertEquals(ToolStatus.FAILED, r.invokeResult("read_document", Map.of("name", "研报.pdf")).status());
        String out = r.invoke("read_document", Map.of("name", "研报.pdf"));

        assertTrue(out.contains("无法读取"), out);
        assertTrue(out.contains("PDF"), out);
        assertTrue(out.contains("导出"), "要给可行动建议: " + out);
    }

    @Test
    void readDocument_missingFile_hintsListInbox(@TempDir Path homeDir) {
        var r = reg(homeDir, AccountContext.local());
        assertEquals(ToolStatus.FAILED, r.invokeResult("read_document", Map.of("name", "不存在.md")).status());
        String out = r.invoke("read_document", Map.of("name", "不存在.md"));
        assertTrue(out.contains("没有这个文件"), out);
        assertTrue(out.contains("list_inbox"), "要提示先列举: " + out);
    }

    @Test
    void readDocument_rejectsPathTraversal(@TempDir Path homeDir) {
        String out = reg(homeDir, AccountContext.local())
            .invoke("read_document", Map.of("name", "../../etc/passwd"));
        assertTrue(out.contains("不得包含"), out);
    }
}
