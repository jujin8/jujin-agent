#!/usr/bin/env bash
set -euo pipefail

if [ "$#" -ne 2 ]; then
  echo "用法: scripts/restore-drill.sh <object-root> <work-dir>" >&2
  exit 2
fi

SOURCE=$(cd "$1" && pwd)
WORK=$2
mkdir -p "$WORK"
RUN_DIR="$(mktemp -d "$WORK/run.XXXXXX")"
BACKUP="$RUN_DIR/backup"
RESTORED="$RUN_DIR/restored"
mkdir -p "$BACKUP" "$RESTORED"
echo "[restore-drill] run dir: $RUN_DIR"

if ! command -v rsync >/dev/null 2>&1; then
  echo "需要 rsync" >&2
  exit 2
fi

echo "[restore-drill] backup: $SOURCE -> $BACKUP"
rsync -a --delete "$SOURCE/" "$BACKUP/"
echo "[restore-drill] restore: $BACKUP -> $RESTORED"
rsync -a --delete "$BACKUP/" "$RESTORED/"

# byte-level tree comparison: objects + .meta must both survive
echo "[restore-drill] compare trees"
diff -r "$SOURCE" "$RESTORED"

objects=$(find "$RESTORED" -path "$RESTORED/.trash" -prune -o -type f ! -name '*.tmp' -print | wc -l | tr -d ' ')
meta=$(find "$RESTORED/.meta" -type f -name '*.meta' 2>/dev/null | wc -l | tr -d ' ')
echo "[restore-drill] restored files=$objects meta=$meta"

if command -v python3 >/dev/null 2>&1; then
  python3 - "$RESTORED" <<'PY'
import hashlib, sys
from pathlib import Path
root = Path(sys.argv[1])
meta = root / ".meta"
bad = []
checked = 0
for p in root.rglob("*"):
    if not p.is_file() or p.name.endswith(".tmp"):
        continue
    rel = p.relative_to(root)
    if rel.parts and rel.parts[0] in {".meta", ".trash"}:
        continue
    side = meta / (str(rel) + ".meta")
    if not side.is_file():
        continue
    want = side.read_text(encoding="utf-8").split("\t", 1)[0]
    got = hashlib.sha256(p.read_bytes()).hexdigest()
    checked += 1
    if got != want:
        bad.append(str(rel))
if bad:
    print("checksum mismatch: " + ", ".join(bad[:10]), file=sys.stderr)
    sys.exit(1)
print(f"[restore-drill] checksum ok objects={checked}")
PY
fi

echo "[restore-drill] OK"
