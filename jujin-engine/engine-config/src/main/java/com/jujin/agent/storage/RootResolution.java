package com.jujin.agent.storage;

import java.nio.file.Path;
import java.util.function.Function;

/**
 * 三个根的**纯解析**（不碰文件系统、不做诊断）—— 全仓唯一一份路径推导规则。
 *
 * <h2>为什么单独抽出来</h2>
 * 这条规则原本有两份实现：{@link StoragePaths} 的静态初值和 {@link DataRootProbe} 各写一遍。
 * 两份立刻分叉了：探针展开 {@code ~}、能看 {@code -D}（走 {@link EnvCascade}）、还会拦
 * {@code ~/.jujin8}；而 {@code StoragePaths} 只读裸环境变量。于是
 * {@code -DJJ_HOME=/x} 时，静态块按 {@code ~/.jujin-agent} 钉死了日志路径，
 * 而容器里注入的却是 {@code /x} —— 同一次启动两个私有根。
 *
 * <p>现在只有这一份：{@link StoragePaths} 静态初值调它，{@link DataRootProbe} 调它之后再
 * 叠加"目录是否存在/是否已初始化/是否可写"的诊断。诊断归探针，规则归这里。
 */
final class RootResolution {

    private RootResolution() { }

    /** 展开 {@code ~} 与 {@code ~/xxx}（其余原样返回）；空值返回 null。 */
    static String expand(String raw, Path userHome) {
        if (raw == null || raw.isBlank()) return null;
        String v = raw.strip();
        if (v.equals("~")) return userHome.toString();
        if (v.startsWith("~/")) return userHome.resolve(v.substring(2)).toString();
        return v;
    }

    /**
     * 私有根：{@code JJ_HOME} → {@code ~/.jujin-agent}（固定名，不随版本改）。
     *
     * <p>这里**不**检查 {@code ~/.jujin8}：那是"拒绝启动"的诊断，属于 {@link DataRootProbe}
     * （启动引导会在任何 store 拿到路径之前先跑它）。
     */
    static Path home(Function<String, String> env, Path userHome) {
        String v = expand(env.apply(StoragePaths.ENV_HOME), userHome);
        return v != null ? Path.of(v).toAbsolutePath().normalize()
            : userHome.resolve(DataRootProbe.HOME_NAME).toAbsolutePath().normalize();
    }

    /** 公开数据根：{@code JJ_DATA} → {@code <程序根>/data}（是否已初始化由探针判断）。 */
    static Path data(Function<String, String> env, Path userHome, Path app) {
        String v = expand(env.apply(StoragePaths.ENV_DATA), userHome);
        return v != null ? Path.of(v).toAbsolutePath().normalize()
            : app.resolve("data").toAbsolutePath().normalize();
    }
}
