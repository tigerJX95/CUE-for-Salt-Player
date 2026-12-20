#!/usr/bin/env bash
# Retry only a Gradle plugin resolution failure before any task has started.
set -euo pipefail
case "${1:-}" in
  test|songsAlbumScopeGate|songsShuffleCoverageGate) ;;
  *) echo "Unknown regression task" >&2; exit 2 ;;
esac
log=$(mktemp)
trap 'rm -f "$log"' EXIT
if bash gradlew --no-daemon --console=plain "$1" 2>&1 | tee "$log"; then
  exit 0
else
  status=( "${PIPESTATUS[@]}" )
fi
if (( status[1] != 0 )); then exit "${status[1]}"; fi
if grep -q '^> Task ' "$log" || ! grep -Fq "could not resolve plugin artifact 'org.jetbrains.kotlin." "$log"; then
  exit "${status[0]}"
fi
echo '::warning::Kotlin plugin resolution failed before tasks started. Retrying once in 10 seconds.'
sleep 10
bash gradlew --no-daemon --console=plain "$1"
