# Shared by the hooks. The check compares file contents, not edit events, so it sees every change whatever made it
# (Edit tool, sed, script, git). No jq or python: these hooks also run under Git Bash on Windows.
root="${CLAUDE_PROJECT_DIR:-$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)}"
cd "$root" || exit 0
state=".claude/state"
mkdir -p "$state"

# "<hash> <path>" for every file a Maven build depends on: the poms and everything under a src/ folder.
snapshot() {
  local files
  files=$(git -c core.quotepath=off ls-files -co --exclude-standard -- pom.xml '*/pom.xml' '*/src/*' 2>/dev/null \
    | sort -u | while IFS= read -r f; do [ -f "$f" ] && printf '%s\n' "$f"; done)
  [ -n "$files" ] || return 0
  paste -d ' ' <(printf '%s\n' "$files" | git hash-object --stdin-paths) <(printf '%s\n' "$files")
}

# Writes stdin to a state file in one step, so that a parallel hook never reads half of it.
save() { cat > "$state/$1.$$" && mv -f "$state/$1.$$" "$state/$1"; }

# Raw (still escaped) value of a JSON string field of $input.
field() {
  printf '%s' "$input" | tr '\n' ' ' | grep -oE "\"$1\"[[:space:]]*:[[:space:]]*\"(\\\\.|[^\"\\\\])*\"" | head -n 1 \
    | sed -E "s/^\"$1\"[[:space:]]*:[[:space:]]*\"//; s/\"\$//"
}
flag() { printf '%s' "$input" | grep -qE "\"$1\"[[:space:]]*:[[:space:]]*true"; }
session() { field session_id | tr -cd 'A-Za-z0-9_-'; }
