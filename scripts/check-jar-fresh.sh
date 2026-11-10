#!/usr/bin/env bash
# 真机验证前的**产物新鲜度**断言：你准备跑的那个 jar，是不是当前源码构建的。
#
# 为什么需要它（2026-11-10 实际踩过）：
#   改完代码 → `mvn test -Dtest=X`（只编译 classes）→ `java -jar target/jujin-agent.jar`
#   → 跑的是**上一份**产物。现象是"改了没生效"，然后开始怀疑代码、怀疑配置、怀疑框架，
#   实际上什么都没错，只是没打包。那天为此浪费了两轮"验证"。
#
# 为什么不能做成 mvn verify 里的测试：verify 的执行顺序是
#   process-classes → test → package
# 也就是**测试跑在打包之前**。所以在 verify 里比"jar 比 classes 旧"永远成立，
# 正常的开发流程会被它自己判红。反过来跳过它，又恰好漏掉真实的危险场景。
# 结论：这条只能是一个**独立的前置检查**（真机验证前跑一次），不能是构建内的断言。
#
# 用法：bash scripts/check-jar-fresh.sh [jar 路径]
#   默认 jujin-agent-app/target/jujin-agent.jar；源码比 jar 新即非零退出。

set -u

jar="${1:-jujin-agent-app/target/jujin-agent.jar}"

if [ ! -f "$jar" ]; then
    echo "✗ 没有产物：$jar —— 先 mvn -o -DskipFrontend=true -pl jujin-agent-app -am package"
    exit 1
fi

# 找比 jar 新的源文件（排除 target 与生成的代码）
newer=$(find . -path '*/src/main/*' \( -name '*.java' -o -name '*.properties' -o -name '*.sql' \) \
    -newer "$jar" -print 2>/dev/null | head -5)

if [ -n "$newer" ]; then
    echo "✗ jar 比源码旧 —— 你正要跑的可能不是当前代码："
    echo "$newer" | sed 's/^/    /'
    echo ""
    echo "  重新打包：mvn -o -DskipFrontend=true -pl jujin-agent-app -am package"
    exit 1
fi

stamp=$(stat -f '%Sm' -t '%Y-%m-%d %H:%M:%S' "$jar" 2>/dev/null \
    || stat -c '%y' "$jar" 2>/dev/null)
echo "✅ $jar 是当前源码构建的（$stamp）"
