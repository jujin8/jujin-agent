#!/bin/bash
# build-jeno.sh — Jeno 冷启动构建（与 Maven pom.xml 并行；不修改、不删除任何 POM）。
#
# 冷启动为什么需要脚本：模块间依赖以 Jeno 原生坐标声明，而工作区替换发生在
# 依赖解析之后。全新克隆时 vendor/ 为空，第一个被依赖的兄弟模块必须先在
# 依赖序上 lock/build/package 到本地 vendor 仓库，后面的模块才能 lock。
# vendor/、分组目录下的 vendor 软链与 jeno.ws.toml 都是本机文件（已 gitignore）；
# jeno.toml / jeno.lock 入库。
#
# 用法:
#   scripts/build-jeno.sh               构建、打包并发布到 vendor（不跑测试）
#   scripts/build-jeno.sh --lint        先跑仓库级 lint + 前端检查/构建（scripts/lint.sh）
#   scripts/build-jeno.sh --test        额外逐模块跑测试（带 JaCoCo agent；需要 Postgres）
#   scripts/build-jeno.sh --coverage    测试后生成 JaCoCo 报告并执行覆盖率门禁
#   scripts/build-jeno.sh --uber        额外打 local-app / local-cli 的 uber jar
#   scripts/build-jeno.sh --skip-build  跳过构建，直接执行 --test / --coverage / --uber
#
# 完整验证（与 CI 等价）：
#   scripts/build-jeno.sh --lint --test --coverage --uber
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
JENO="${JENO:-$HOME/.jeno/bin/jeno}"
if [ ! -x "$JENO" ] && [ -f "$JENO.cmd" ]; then JENO="$JENO.cmd"; fi
if [ ! -x "$JENO" ]; then
  echo "未找到 jeno（${JENO}）；设置 JENO 指向可执行文件" >&2
  exit 1
fi
VENDOR="$ROOT/vendor"
mkdir -p "$VENDOR"
# 嵌套模块的 [repos.vendor] 写 ../vendor：在三个分组目录下建指向根 vendor 的软链，
# 这样 jeno.lock 里的本地产物路径是可移植的 file:../vendor/...
for group in jujin-engine jujin-cloud jujin-local; do
  link="$ROOT/$group/vendor"
  if [ ! -e "$link" ] && [ ! -L "$link" ]; then ln -s ../vendor "$link"; fi
done
MODULES=(
  jujin-bff
  jujin-engine/engine-model
  jujin-engine/engine-config
  jujin-engine/engine-runtime
  jujin-engine/engine-ports
  jujin-engine/engine-session
  jujin-engine/engine-effects
  jujin-engine/engine-account
  jujin-engine/engine-ledger
  jujin-engine/engine-content
  jujin-engine/engine-indicators
  jujin-engine/engine-quant
  jujin-engine/engine-judgment
  jujin-engine/engine-llm
  jujin-engine/engine-harness
  jujin-engine/engine-market
  jujin-engine/engine-memory
  jujin-engine/engine-assess
  jujin-engine/engine-abilities
  jujin-engine/engine-http-support
  jujin-engine/engine-composition
  jujin-engine/engine-testkit
  jujin-cloud/cloud-core
  jujin-engine/engine-http-handlers
  jujin-cloud/cloud-http
  jujin-cloud/cloud-ops
  jujin-cloud/cloud-runner
  jujin-local/local-adapters
  jujin-local/local-storage
  jujin-local/local-market
  jujin-local/local-http
  jujin-local/local-app
  jujin-local/local-cli
)
RUN_TESTS=0
RUN_BUILD=1
BUILD_UBER=0
RUN_LINT=0
RUN_COVERAGE=0
for arg in "$@"; do
  case "$arg" in
    --lint) RUN_LINT=1 ;;
    --test) RUN_TESTS=1 ;;
    --coverage) RUN_COVERAGE=1 ;;
    --uber) BUILD_UBER=1 ;;
    --skip-build) RUN_BUILD=0 ;;
    *) echo "未知参数: $arg" >&2; exit 2 ;;
  esac
done

# 工作区文件是本机文件（gitignore）：干净 clone 首次构建时生成，供 jeno verify /
# workspace 解析使用；不依赖上一级目录中可能存在的同名文件。
if [ ! -f "$ROOT/jeno.ws.toml" ]; then
  {
    echo "[ws]"
    printf 'modules = ['
    first=1
    for m in "${MODULES[@]}"; do
      if [ "$first" = 1 ]; then first=0; else printf ', '; fi
      printf '"%s"' "$m"
    done
    echo ']'
  } > "$ROOT/jeno.ws.toml"
fi


# 测试共享类：Jeno 0.3.19 支持消费 Maven test-jar（classifier = tests），但不替
# 生产者打包测试 jar。对会被其他模块测试依赖的两个模块，编译 src/test/java 并在
# vendor 的 Maven 布局下生成 <artifact>-<version>-tests.jar 与最小 POM。jar 用固定
# 时间戳，保证冷启动重复生成的 sha256 稳定（与提交的 jeno.lock 对齐）。
build_maven_test_jar() {
  local module="$1" artifact version cp src_list jarfile dest
  artifact="$(sed -n 's/^name = "\(.*\)"/\1/p' "$ROOT/$module/jeno.toml" | head -1)"
  version="$(sed -n 's/^version = "\(.*\)"/\1/p' "$ROOT/$module/jeno.toml" | head -1)"
  cd "$ROOT/$module"
  rm -rf target/test-classes
  mkdir -p target/test-classes
  cp="$("$JENO" classpath --test)"
  src_list="$PWD/target/jeno-test-sources.txt"
  find src/test/java -name '*.java' | LC_ALL=C sort > "$src_list"
  javac --release 25 -encoding UTF-8 -cp "$cp" -d target/test-classes @"$src_list"
  rm -f "$src_list"
  # Maven test-jar 会带上 src/test/resources（如 postgres-test.properties），保持一致。
  if [ -d src/test/resources ]; then cp -R src/test/resources/. target/test-classes/; fi
  jarfile="target/${artifact}-${version}-tests.jar"
  jar --create --file "$jarfile" --date 2020-01-01T00:00:02Z -C target/test-classes .
  dest="$VENDOR/com/jujin8/freeway/${artifact}/${version}"
  mkdir -p "$dest"
  cp "$jarfile" "$dest/${artifact}-${version}-tests.jar"
  cp "target/dist/${artifact}-${version}.jar" "$dest/${artifact}-${version}.jar"
  cat > "$dest/${artifact}-${version}.pom" <<POM
<?xml version="1.0" encoding="UTF-8"?>
<project xmlns="http://maven.apache.org/POM/4.0.0">
  <modelVersion>4.0.0</modelVersion>
  <groupId>com.jujin8.freeway</groupId>
  <artifactId>${artifact}</artifactId>
  <version>${version}</version>
  <packaging>jar</packaging>
</project>
POM
}

if [ "$RUN_LINT" = 1 ]; then
  echo "==> lint + frontend"
  bash "$ROOT/scripts/lint.sh"
fi

if [ "$RUN_BUILD" = 1 ]; then
  for m in "${MODULES[@]}"; do
    echo "==> $m"
    ( cd "$ROOT/$m"
      "$JENO" lock
      "$JENO" build
      "$JENO" package
      case "$m" in
        jujin-local/local-app|jujin-local/local-cli) ;;
        *) "$JENO" publish "local:$VENDOR" ;;
      esac
    )
    case "$m" in
      jujin-engine/engine-market|jujin-cloud/cloud-core) build_maven_test_jar "$m" ;;
    esac
  done
  echo "==> jeno verify"
  ( cd "$ROOT" && "$JENO" verify >/dev/null )
fi

if [ "$RUN_TESTS" = 1 ]; then
  for m in "${MODULES[@]}"; do
    if [ ! -d "$ROOT/$m/src/test/java" ]; then continue; fi
    echo "==> test $m"
    ( cd "$ROOT/$m"
      rm -f target/jacoco.exec
      JJ_HOME="$PWD/target/test-home" JJ_DATA="$PWD/target/test-data" "$JENO" test
    )
  done
fi

if [ "$RUN_COVERAGE" = 1 ]; then
  echo "==> coverage report + gate"
  bash "$ROOT/scripts/jeno-coverage.sh" --skip-tests
fi

if [ "$BUILD_UBER" = 1 ]; then
  VERSION="$(sed -n 's/^version = "\(.*\)"/\1/p' "$ROOT/jujin-local/local-app/jeno.toml" | head -1)"
  # 前端产物若已在 jujin-webui/dist 构建好，则嵌入 app 的 classes/frontend；
  # 未构建时只打不含前端的 uber jar（前端构建仍由 jujin-webui npm 脚本负责）。
  FRONTEND_DIST="$ROOT/jujin-webui/dist"
  FRONTEND_TARGET="$ROOT/jujin-local/local-app/target/classes/frontend"
  rm -rf "$FRONTEND_TARGET"
  if [ -f "$FRONTEND_DIST/index.html" ]; then
    mkdir -p "$FRONTEND_TARGET"
    cp -R "$FRONTEND_DIST/." "$FRONTEND_TARGET/"
  else
    echo "note: jujin-webui/dist 不存在 — uber jar 不含前端" >&2
  fi
  ( cd "$ROOT/jujin-local/local-app" && "$JENO" package --uber )
  ( cd "$ROOT/jujin-local/local-cli" && "$JENO" package --uber )
  # 与 Maven 产物路径保持一致，现有 bin/ 与 smoke 脚本可直接使用。
  cp "$ROOT/jujin-local/local-app/target/dist/jujin-local-app-${VERSION}-uber.jar" \
     "$ROOT/jujin-local/local-app/target/jujin-agent.jar"
  cp "$ROOT/jujin-local/local-cli/target/dist/jujin-local-cli-${VERSION}-uber.jar" \
     "$ROOT/jujin-local/local-cli/target/jujin-local-cli-${VERSION}.jar"
fi
echo "✅ jeno build 完成"
