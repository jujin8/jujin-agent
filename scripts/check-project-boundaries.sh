#!/usr/bin/env bash
# Target-project dependency boundaries.
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
fail=0
report() { echo "❌ $1" >&2; fail=1; }

scan_imports() { # dir regex message
  local dir="$1" pattern="$2" message="$3"
  [ -d "$dir" ] || return 0
  while IFS= read -r hit; do report "$message: $hit"; done < <(
    find "$dir" -path '*/src/*' -name '*.java' -type f -print0 2>/dev/null \
      | xargs -0 -r grep -InE "$pattern" 2>/dev/null || true
  )
}

scan_poms() { # dir regex message
  local dir="$1" pattern="$2" message="$3"
  [ -d "$dir" ] || return 0
  while IFS= read -r hit; do report "$message: $hit"; done < <(
    find "$dir" -name pom.xml -type f -print0 2>/dev/null \
      | xargs -0 -r grep -nE "$pattern" 2>/dev/null || true
  )
}

scan_compile_poms() { # dir regex message (ignore test-scope dependencies)
  local dir="$1" pattern="$2" message="$3"
  [ -d "$dir" ] || return 0
  while IFS= read -r hit; do
    case "$hit" in *"<scope>test</scope>"*) continue ;; esac
    report "$message: $hit"
  done < <(
    find "$dir" -name pom.xml -type f -print0 2>/dev/null \
      | xargs -0 -r grep -nE "$pattern" 2>/dev/null || true
  )
}

# engine: no host implementation imports, no production main, no host project deps
scan_imports "$ROOT/jujin-engine" 'import com\.jujin\.agent\.(cloud|local|server|bff|web\.local)(\.|;)' 'engine imports host implementation'
while IFS= read -r hit; do report "engine owns production main(): $hit"; done < <(
  find "$ROOT/jujin-engine" -path '*/src/main/*' -name '*.java' -type f -print0 2>/dev/null \
    | xargs -0 -r grep -In 'public static void main' 2>/dev/null || true
)
scan_poms "$ROOT/jujin-engine" '<artifactId>jujin-(local|cloud|bff)</artifactId>' 'engine declares host dependency'

# local: no cloud/server Java implementation
scan_imports "$ROOT/jujin-local" 'import com\.jujin\.agent\.(cloud|server)(\.|;)' 'local imports cloud/server'
scan_poms "$ROOT/jujin-local" '<artifactId>jujin-(cloud|bff)</artifactId>' 'local declares cloud dependency'

# cloud: no local/server/web/lifecycle implementation
scan_imports "$ROOT/jujin-cloud" 'import com\.jujin\.agent\.(local|server|web\.local)(\.|;)' 'cloud imports local/server'
scan_poms "$ROOT/jujin-cloud" '<artifactId>jujin-(local|bff)</artifactId>|<artifactId>jujin-local-http</artifactId>' 'cloud declares local/server dependency'

# Cloud deployable entrypoints are siblings: core never imports http/runner,
# cloud-http never imports runner, cloud-runner never imports cloud-http (main source only).
scan_imports "$ROOT/jujin-cloud/cloud-core/src/main/java" 'import com\.jujin\.agent\.cloud\.(http|runner)(\.|;)' 'cloud-core imports cloud-http/runner'
scan_imports "$ROOT/jujin-cloud/cloud-http/src/main/java" 'import com\.jujin\.agent\.cloud\.runner(\.|;)' 'cloud-http imports runner'
scan_imports "$ROOT/jujin-cloud/cloud-runner/src/main/java" 'import com\.jujin\.agent\.cloud\.http(\.|;)' 'cloud-runner imports cloud-http'
scan_compile_poms "$ROOT/jujin-cloud/cloud-core" '<artifactId>jujin-cloud-(http|runner)</artifactId>' 'cloud-core declares cloud-http/runner dependency'
scan_compile_poms "$ROOT/jujin-cloud/cloud-http" '<artifactId>jujin-cloud-runner</artifactId>' 'cloud-http declares runner dependency'
scan_compile_poms "$ROOT/jujin-cloud/cloud-runner" '<artifactId>jujin-cloud-http</artifactId>' 'cloud-runner declares cloud-http dependency'

# BFF: contracts/HTTP only, no engine/cloud/local/server Java or Maven implementation deps
scan_imports "$ROOT/jujin-bff" 'import com\.jujin\.(agent|cloud|local|server)(\.|;)' 'bff imports implementation project'
scan_poms "$ROOT/jujin-bff" '<artifactId>jujin-(engine|local|cloud)</artifactId>|<artifactId>jujin-agent-[a-z-]+</artifactId>' 'bff declares implementation dependency'

if [ "$fail" -ne 0 ]; then exit 1; fi
echo "✅ 项目边界守卫通过（engine 不依赖 host；local/cloud/bff 方向正确）"
