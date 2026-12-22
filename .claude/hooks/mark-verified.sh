#!/usr/bin/env bash
# Run by hand when the hooks could not see the build.
#   mark-verified.sh <log file>          the log of a build that ran in the background or was redirected
#   mark-verified.sh --no-build-needed   the change needs no build; say so to the user
case "$1" in
  --no-build-needed) ;;
  ''|-*) sed -n '2,4p' "$0"; exit 1 ;;
  *)
    [ -f "$1" ] || { echo "No such log: $1" >&2; exit 1; }
    log=$(cd "$(dirname "$1")" && pwd)/$(basename "$1") ;;
esac
. "$(dirname "$0")/lib.sh"
now=$(snapshot)
if [ -n "$log" ]; then
  if ! grep -q 'BUILD SUCCESS' "$log" || grep -qE 'BUILD FAILURE|COMPILATION ERROR' "$log"; then
    echo "This log does not show a successful build: $log" >&2; exit 1
  fi
  newer=$(printf '%s\n' "$now" | cut -d ' ' -f 2- | while IFS= read -r f; do [ "$f" -nt "$log" ] && printf '%s\n' "$f"; done)
  if [ -n "$newer" ]; then
    printf 'Changed after this build, run it again:\n%s\n' "$newer" >&2; exit 1
  fi
fi
printf '%s\n' "$now" | save verified
echo "Recorded: the current sources count as verified."
