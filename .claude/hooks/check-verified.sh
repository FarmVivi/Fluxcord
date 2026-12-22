#!/usr/bin/env bash
# Stop hook: refuse to end the turn while sources changed since the start of the turn and no build covers them.
# Second pass (stop_hook_active) always lets the turn end, to avoid an infinite loop.
input=$(cat)
. "$(dirname "$0")/lib.sh"
id=$(session)
base="$state/base-$id"
[ -n "$id" ] && [ -f "$base" ] || exit 0
now=$(snapshot)
[ -n "$now" ] || exit 0
if [ "$now" = "$(cat "$base")" ] || [ "$now" = "$(cat "$state/verified" 2>/dev/null)" ]; then
  rm -f "$state/pending-$id"
  exit 0
fi
: > "$state/pending-$id"
flag stop_hook_active && exit 0
files=$(diff "$base" <(printf '%s\n' "$now") | sed -nE 's/^[<>] [0-9a-f]+ //p' | sort -u)
{
  echo "Sources changed and no successful Maven build or test covers their current content:"
  printf '%s\n' "$files" | head -n 15 | sed 's/^/  /'
  [ "$(printf '%s\n' "$files" | wc -l)" -gt 15 ] && echo "  ..."
  echo "Run the /verify skill and fix any failure before finishing."
  echo "If the build ran in the background or its output went to a file: bash .claude/hooks/mark-verified.sh <log file>"
  echo "If the change truly needs no build, or is not yours, say so and run: bash .claude/hooks/mark-verified.sh --no-build-needed"
} >&2
exit 2
