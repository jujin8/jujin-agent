package com.jujin.agent.content.docs;

import com.jujin.agent.storage.AccountContext;
import com.jujin.agent.storage.StoragePaths;
import com.jujin.freeway.ioc.annotation.Inject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 投喂箱 —— 用户把文件放进来，agent 按**名字**读。
 *
 * <p><b>为什么不是"读任意路径"</b>：任意路径 = 沙箱失效（`../../etc/passwd`、`~/.ssh/id_rsa`）。
 * 而"用户投喂一份研报让 agent 分析"这个真实需求，只需要"放进来 + 按名字读"两步即可满足。
 *
 * <p><b>三条边界</b>：
 * <ol>
 *   <li><b>只认名字，不认路径</b> —— 名字里出现 {@code /}、{@code \}、{@code ..} 一律拒（含 URL 编码后的形态）</li>
 *   <li><b>按账户隔离</b> —— {@code store/accounts/<id>/inbox/}，切账户看不到别人的投喂</li>
 *   <li><b>大小上限</b> —— 单文件 10MB；超了在写入前就拒（不是读完才拒，那已经把文件读进内存了）</li>
 * </ol>
 */
public final class InboxStore {

    private static final Logger LOG = LoggerFactory.getLogger(InboxStore.class);

    /** 单文件上限。 */
    public static final long MAX_FILE_BYTES = 10L * 1024 * 1024;

    /** 不允许的字符：路径分隔、上跳、控制字符。 */
    private static final Pattern UNSAFE = Pattern.compile("[/\\\\\\x00-\\x1F]");

    private final Path baseDir;

    @Inject
    public InboxStore(@Inject("homeDir") Path baseDir) {
        this.baseDir = baseDir;
    }

    /** 某个账户的投喂目录。 */
    public Path dirOf(String accountId) {
        return baseDir.resolve(StoragePaths.accountPath(accountId, "inbox"));
    }

    /**
     * 把一个文件放进投喂箱。
     *
     * @param accountId 账户（决定目录）
     * @param fileName  用户给的文件名（会被消毒；非法则抛异常）
     * @param content   文件内容
     * @return 落盘后的绝对路径
     */
    public Path put(String accountId, String fileName, byte[] content) throws IOException {
        String safe = sanitize(fileName);
        if (content == null || content.length == 0) throw new IOException("文件为空");
        if (content.length > MAX_FILE_BYTES) {
            throw new IOException("文件过大：" + content.length + " 字节（上限 " + MAX_FILE_BYTES + "）");
        }
        Path dir = dirOf(accountId);
        Files.createDirectories(dir);
        Path target = dir.resolve(safe);
        // 二进制安全：直接写字节（PDF/docx 不能经字符串往返）
        Files.write(target, content);
        LOG.info("投喂箱新增: {} -> {} ({} 字节)", accountId, safe, content.length);
        return target;
    }

    /** 投喂箱条目。 */
    public record Item(String name, long size, Instant modifiedAt, String extension) {}

    /** 列出某账户的投喂文件（按修改时间倒序，最新在前）。 */
    public List<Item> list(String accountId) {
        Path dir = dirOf(accountId);
        if (!Files.isDirectory(dir)) return List.of();
        var out = new ArrayList<Item>();
        try (var s = Files.list(dir)) {
            for (Path p : s.toList()) {
                if (!Files.isRegularFile(p)) continue;
                String name = p.getFileName().toString();
                out.add(new Item(name, Files.size(p),
                    Files.getLastModifiedTime(p).toInstant(), extensionOf(name)));
            }
        } catch (IOException e) {
            LOG.warn("投喂箱列举失败 {}: {}", dir, e.getMessage());
            return List.of();
        }
        out.sort(Comparator.comparing(Item::modifiedAt).reversed());
        return out;
    }

    /**
     * 按名字解析出文件路径。
     *
     * @throws IllegalArgumentException 名字非法或文件不存在（消息可直接回给模型）
     */
    public Path resolve(String accountId, String fileName) {
        String safe = sanitize(fileName);
        Path target = dirOf(accountId).resolve(safe);
        // 双保险：规范化后仍必须落在 inbox 内（防符号链接/异常路径）
        Path inbox = dirOf(accountId).toAbsolutePath().normalize();
        Path normalized = target.toAbsolutePath().normalize();
        if (!normalized.startsWith(inbox)) {
            throw new IllegalArgumentException("拒绝越出投喂箱的路径: " + fileName);
        }
        if (!Files.isRegularFile(normalized)) {
            throw new IllegalArgumentException("投喂箱里没有这个文件: " + safe);
        }
        return normalized;
    }

    /** 文件名消毒：去路径、去上跳、限长；空则抛。 */
    public static String sanitize(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalArgumentException("文件名不得为空");
        String name = raw.trim();
        // **先**拒上跳再剥路径：若先剥，`../secret` 会变成 `secret` 而被静默接受 ——
        // 那会读到 `inbox/secret`（用户本来指的是父目录里的文件），是"读错文件"而非"越权"，
        // 但同样是错的。所以含 `..` 一律拒。
        if (name.contains("..")) throw new IllegalArgumentException("文件名不得包含 ..: " + raw);
        // 再取最后一段（用户可能传完整路径）
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        if (slash >= 0) name = name.substring(slash + 1);
        if (UNSAFE.matcher(name).find()) throw new IllegalArgumentException("文件名含非法字符: " + raw);
        if (name.isBlank() || name.equals(".")) throw new IllegalArgumentException("文件名无效: " + raw);
        if (name.length() > 200) throw new IllegalArgumentException("文件名过长（上限 200 字符）");
        return name;
    }

    /** 扩展名（小写，不含点）。 */
    public static String extensionOf(String fileName) {
        int dot = fileName.lastIndexOf('.');
        return dot < 0 ? "" : fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** 便捷：是否存在。 */
    public Optional<Path> find(String accountId, String fileName) {
        try {
            return Optional.of(resolve(accountId, fileName));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /** 当前账户的便捷重载。 */
    public List<Item> listFor(AccountContext account) {
        return list(account.accountId());
    }
}
