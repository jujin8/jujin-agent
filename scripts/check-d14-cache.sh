#!/usr/bin/env bash
# D14 多进程缓存压测（手动；普通 CI 不跑 4 个 JVM）。
set -euo pipefail
cd "$(dirname "$0")/.."
D14_STRESS=true mvn -o -pl jujin-engine/engine-quant -am \
  -DskipFrontend=true \
  -Dtest=ScoringSignalProviderCacheMultiProcessTest \
  -Dsurefire.failIfNoSpecifiedTests=false test
