package com.jujin.agent.abilities.document;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.content.docs.DocumentExtractor;
import com.jujin.agent.content.docs.DocumentStore;
import com.jujin.agent.content.docs.InboxStore;
import com.jujin.agent.runtime.tool.Tool;
import com.jujin.agent.runtime.tool.ToolResult;
import com.jujin.agent.runtime.tool.ToolRegistry;
import com.jujin.freeway.ioc.annotation.Inject;

import java.nio.file.Files;
import java.util.List;
import java.util.Map;

/**
 * 投喂箱工具 —— `list_inbox` 与 `read_document`。
 *
 * <p>满足"给 agent 一份研报让它分析"，但**只认名字不认路径**：
 * 文件由用户经 TUI/HTTP 放进当前账户的 {@code inbox/}，agent 只能列举与读箱子里的东西。
 *
 * <p>读进来之后走**同一条物化通道**（{@link DocumentStore}）：一次解析多次使用，
 * 同时被 {@code doc_search} 索引 —— 投喂变成资产积累，而不是一次性投喂。
 */
public final class DocumentAbility implements com.jujin.agent.runtime.tool.Ability {

    private final InboxStore inbox;
    private final DocumentStore docs;

    /** PDF 文字抽取器（PDFBox；扫描件再走 OCR）。 */
    private final com.jujin.agent.content.docs.PdfTextExtractor pdf;

    /** 扫描件 OCR 降级（当前生产装配为显式降级占位）。 */
    private final com.jujin.agent.content.docs.PdfOcrExtractor ocr;

    public DocumentAbility(InboxStore inbox, DocumentStore docs) {
        this(inbox, docs, com.jujin.agent.content.docs.PdfTextExtractor.UNAVAILABLE,
            com.jujin.agent.content.docs.PdfOcrExtractor.UNAVAILABLE);
    }

    public DocumentAbility(InboxStore inbox, DocumentStore docs,
                           com.jujin.agent.content.docs.PdfTextExtractor pdf) {
        this(inbox, docs, pdf, com.jujin.agent.content.docs.PdfOcrExtractor.UNAVAILABLE);
    }

    @Inject
    public DocumentAbility(InboxStore inbox, DocumentStore docs,
                           com.jujin.agent.content.docs.PdfTextExtractor pdf,
                           com.jujin.agent.content.docs.PdfOcrExtractor ocr) {
        this.inbox = inbox;
        this.docs = docs;
        this.pdf = pdf == null ? com.jujin.agent.content.docs.PdfTextExtractor.UNAVAILABLE : pdf;
        this.ocr = ocr == null ? com.jujin.agent.content.docs.PdfOcrExtractor.UNAVAILABLE : ocr;
    }

    /** 把两个工具注册进给定注册表（需要账户上下文）。 */
    // ── Ability（能力层）────────────────────────────────────
    @Override public String id() { return "document"; }
    @Override public String name() { return "投喂文档"; }
    @Override public String description() { return "列出并读取用户放进投喂箱的文件"; }
    @Override public String whenToUse() { return "用户说「我刚发的那份/我上传的报告」时"; }

    @Override public java.util.List<Tool> toolsFor(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        var a = accountOf(ctx);
        return java.util.List.of(listInbox(a), readDocument(a));
    }

    /** 从能力上下文还原账户对象（runtime 只给 id/名，业务对象留在本层构造）。 */
    private static AccountContext accountOf(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        return new AccountContext(ctx.accountId(), ctx.accountName(), null,
            com.jujin.agent.storage.Market.valueOf(ctx.market()));
    }

    private static com.jujin.agent.storage.Market marketOf(com.jujin.agent.runtime.tool.AbilityContext ctx) {
        return com.jujin.agent.storage.Market.valueOf(ctx.market());
    }

public void registerInto(ToolRegistry reg, AccountContext account) {
        reg.register(listInbox(account));
        reg.register(readDocument(account));
    }

    // ── list_inbox ──────────────────────────────────────────

    Tool listInbox(AccountContext account) {
        return new Tool() {
            @Override public String name() { return "list_inbox"; }
            @Override public String description() {
                return "列出用户投喂给你的文件（当前账户的收件箱）。用户说「我刚发的那份」「我上传的报告」时，先用它确认到底有哪些文件。";
            }
            @Override public String whenToUse() { return "用户说「我刚发的那份/我上传的报告」，先确认有哪些文件"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of());
            }
            @Override public ToolResult invoke(Map<String, Object> args) throws Exception {
                return ToolResult.ok(invokeText(args));
            }

            private String invokeText(Map<String, Object> args) {
                var items = inbox.listFor(account);
                if (items.isEmpty()) {
                    return "投喂箱是空的（账户：" + account.accountName()
                        + "）。用户需要先把文件放进收件箱。";
                }
                var sb = new StringBuilder("投喂箱里有 " + items.size() + " 个文件（账户："
                    + account.accountName() + "）：\n");
                for (var it : items) {
                    sb.append("- ").append(it.name())
                        .append("  ").append(humanSize(it.size()))
                        .append(DocumentExtractor.isSupported(it.name(), pdf) ? "" : "  [格式暂不支持抽取]")
                        .append("\n");
                }
                sb.append("\n用 read_document 读取其中某一个（传文件名，不要传路径）。");
                return sb.toString();
            }
        };
    }

    // ── read_document ───────────────────────────────────────

    Tool readDocument(AccountContext account) {
        return new Tool() {
            @Override public String name() { return "read_document"; }
            @Override public String description() {
                return "读取用户投喂的文件正文（只接受文件名，不接受路径）。支持 txt/md/csv/json/html；"
                    + "pdf 与 office 暂不可用（会明确告知）。读过的内容会进本地检索，以后能用 doc_search 搜到。";
            }
            @Override public String whenToUse() { return "已知投喂箱里的文件名，要读正文"; }
            @Override public com.jujin.agent.runtime.core.Sensitivity sensitivity() { return com.jujin.agent.runtime.core.Sensitivity.READ; }
            @Override public Map<String, Object> parametersSchema() {
                return Map.of("type", "object", "properties", Map.of(
                    "name", Map.of("type", "string",
                        "description", "投喂箱里的文件名（如 某券商研报.md），不要传路径")),
                    "required", List.of("name"));
            }

            @Override public ToolResult invoke(Map<String, Object> args) {
                String name = String.valueOf(args.get("name")).trim();
                java.nio.file.Path file;
                try {
                    file = inbox.resolve(account.accountId(), name);
                } catch (IllegalArgumentException e) {
                    // 名字非法/不存在 —— 原因回给模型，并提示先 list_inbox
                    return ToolResult.failed(e.getMessage() + "（可先用 list_inbox 查看有哪些文件）");
                }
                try {
                    byte[] bytes = Files.readAllBytes(file);
                    var ex = DocumentExtractor.extract(name, bytes, pdf, ocr);
                    if (!ex.supported()) {
                        // **明确告知不支持**，绝不返回空正文（否则模型会断言"文件里没内容"）
                        return ToolResult.failed("无法读取 " + name + "：" + ex.note());
                    }
                    var ref = docs.materialize(account.accountId(), DocumentStore.Kind.UPLOAD, name,
                        ex.title(), ex.text(), ex.truncated(), null);

                    var sb = new StringBuilder();
                    sb.append("文件：").append(name).append("\n");
                    if (ex.title() != null && !ex.title().isBlank()) sb.append("标题：").append(ex.title()).append("\n");
                    sb.append("字符数：").append(ref.chars());
                    if (ex.truncated()) sb.append("（**已截断**，原文更长 —— 结论请只基于给出的部分**）");
                    sb.append("\n来源：").append(ref.id()).append("\n");
                    if (ex.note() != null && !ex.note().isBlank()) {
                        sb.append("说明：").append(ex.note()).append("\n");
                    }
                    sb.append("\n").append(ex.text());
                    return ToolResult.ok(sb.toString());
                } catch (java.io.IOException e) {
                    return ToolResult.failed("读取失败：" + e.getMessage() + "（" + name + "）");
                }
            }
        };
    }

    private static String humanSize(long bytes) {
        if (bytes < 1024) return bytes + "B";
        if (bytes < 1024 * 1024) return String.format("%.1fKB", bytes / 1024.0);
        return String.format("%.1fMB", bytes / (1024.0 * 1024));
    }
}
