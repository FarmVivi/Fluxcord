#!/usr/bin/env bash
# PostToolUse hook (Bash): when a Maven command that at least compiles succeeded, record the sources as verified.
input=$(cat)
case "$input" in *mvn*|*build.sh*) ;; *) exit 0 ;; esac
. "$(dirname "$0")/lib.sh"
# A background command has only started: its log goes through mark-verified.sh.
flag run_in_background && exit 0
[ -n "$(field backgroundTaskId)" ] && exit 0

# One simple command per line, then keep those that really start Maven (not "grep mvn" or a commit message).
raw=$(field command)
command=$(printf '%s' "$raw" | sed -E 's/\\n/;/g; s/\\t/ /g; s/\\"/"/g; s/\\\\/\\/g')
prefix='^[[:space:]({]*(([A-Za-z_][A-Za-z_0-9]*=[^ ]*|time|nice|env|timeout [^ ]+|taskset -c [^ ]+) +)*'
maven=$(printf '%s\n' "$command" | sed -E "s/'[^']*'/Q/g; s/\"[^\"]*\"/Q/g" | tr ';&|' '\n\n\n' \
  | grep -E "$prefix(([^ ]*/)?mvnw?(\.cmd)? |(podman|docker) run .* mvn )" \
  | grep -E ' (compile|test-compile|test|package|verify|install|deploy)( |\)|$)')
printf '%s\n' "$command" | tr ';&|' '\n\n\n' | grep -qE "$prefix((ba)?sh +)?([^ ]*/)?build\.sh( |\$)" && maven="$maven build.sh"
[ -n "$maven" ] || exit 0

# A pipe or a ";" can hide the exit status, so the output has to agree.
output=${input#*\"tool_response\"}
if printf '%s' "$output" | grep -qE 'BUILD FAILURE|COMPILATION ERROR|\[ERROR\]|(Failures|Errors): [1-9]'; then
  exit 0
fi
if ! printf '%s' "$output" | grep -q 'BUILD SUCCESS'; then
  # Quiet mode prints nothing on success and [ERROR] lines on failure, unless they were sent elsewhere.
  printf '%s\n' "$maven" | grep -qE ' (-q|--quiet)( |$)' || exit 0
  printf '%s' "$command" | sed -E 's/2>&1//g' | grep -qE '>|\| *(grep|wc)|\|\|' && exit 0
fi
snapshot | save verified
exit 0
