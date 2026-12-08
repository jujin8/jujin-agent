#!/usr/bin/env bash
# Dynamic, class-level internal dependency guard. See scripts/check-deps.py.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
exec python3 "$ROOT/scripts/check-deps.py"
