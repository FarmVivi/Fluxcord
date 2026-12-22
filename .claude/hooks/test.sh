#!/usr/bin/env bash
# Exercises the hooks in a throwaway repository: bash .claude/hooks/test.sh (needs jq). Run it after changing a hook.
# The repository stays in the system's temporary folder.
H=$(cd "$(dirname "$0")" && pwd)
T=$(mktemp -d); export CLAUDE_PROJECT_DIR=$T; cd "$T" || exit 1; git init -q .
failed=0
mkdir -p .claude/hooks m/src/main "m/src/a b"; cp "$H"/* .claude/hooks; echo '*' > .claude/.gitignore; H=$T/.claude/hooks
echo a > m/src/main/A.java; echo é > "m/src/a b/é.yml"; echo p > pom.xml; echo d > README.md; git add . ; git -c commit.gpgsign=false -c user.name=t -c user.email=t@t commit -qm x
start(){ jq -nc --arg s "${1:-s1}" '{session_id:$s,prompt:"hi \"x\""}' | bash $H/turn-start.sh; }
stop(){ jq -n --arg s "${2:-s1}" --argjson a ${1:-false} '{session_id:$s,stop_hook_active:$a}' | bash $H/check-verified.sh 2>err; echo $?; }
bash_(){ jq -nc --arg c "$1" --arg o "$2" --argjson b ${3:-false} '{session_id:"s1",tool_name:"Bash",tool_input:{command:$c,run_in_background:$b},tool_response:{stdout:$o,stderr:""}}' | bash $H/mark-build.sh; }
ok(){ [ "$2" = "$3" ] && echo "ok   $1" || { echo "FAIL $1: got $2 want $3"; cat err; failed=1; }; }
n=0; chg(){ n=$((n+1)); echo $n >> m/src/main/A.java; }
start; ok "nothing changed" $(stop) 0
echo z >> README.md; ok "docs only" $(stop) 0
sed -i s/a/b/ m/src/main/A.java; ok "shell edit blocks" $(stop) 2; grep -q A.java err && echo "ok   names the file"
ok "second pass" $(stop true) 0; start; ok "still pending next turn" $(stop) 2
sed -i s/b/a/ m/src/main/A.java; ok "reverted" $(stop) 0
echo n > m/src/New.java; ok "new file" $(stop) 2; rm m/src/New.java; rm "m/src/a b/é.yml"; ok "deleted" $(stop) 2; grep é.yml err >/dev/null && echo "ok   names accented path"
bash_ 'mvn -B test' '[INFO] BUILD SUCCESS'; ok "build clears" $(stop) 0
t(){ chg; bash_ "$2" "$3" $5; ok "$1" $(stop) $4; }
t "grep mvn" 'grep mvn x' 'BUILD SUCCESS' 2
t "commit msg" 'git commit -m "x; mvn -q test"' '' 2
t "dependency:tree" 'mvn dependency:tree' 'BUILD SUCCESS' 2
t "clean only" 'mvn clean' 'BUILD SUCCESS' 2
t "quiet ok" 'mvn -q test -pl core' '' 0
t "quiet tail ok" 'cd x && mvn -q -pl a -am test 2>&1 | tail -30' '' 0
t "quiet tail fail" 'mvn -q test 2>&1 | tail -30' '[ERROR] boom' 2
t "quiet to file" 'mvn -q test > b.log' '' 2
t "masked failure" 'mvn test | tail' '[INFO] BUILD FAILURE' 2
t "test failures" 'mvn test; true' 'Tests run: 3, Failures: 1 BUILD SUCCESS' 2
t "background" 'mvn -q test' '' 2 true
t "podman" 'time podman run --rm -v $W:/w maven@sha256:1 mvn -B -o -pl a -am test' 'BUILD SUCCESS' 0
t "newline+quotes" $'echo "a"\nJAVA_HOME="/x y" mvn -Dtest="A#b" test' 'BUILD SUCCESS' 0
t "sh -c mvn" 'bash ./build.sh' 'BUILD SUCCESS' 0
t "clean package" 'mvn -B -ntp clean package' 'BUILD SUCCESS' 0
chg; ok "before log" $(stop) 2; echo 'BUILD SUCCESS' > b.log; touch -d '+2 sec' b.log; bash $H/mark-verified.sh b.log >/dev/null; ok "log" $(stop) 0
touch -d '-1 hour' b.log; chg; bash $H/mark-verified.sh b.log 2>/dev/null; ok "stale log refused" $? 1; ok "stale log blocks" $(stop) 2
echo FAIL > b.log; bash $H/mark-verified.sh b.log 2>/dev/null; ok "failed log refused" $? 1
bash $H/mark-verified.sh --no-build-needed >/dev/null; ok "no build needed" $(stop) 0
chg; start s2; ok "user's edit before the turn" $(stop false s2) 0; ok "unknown session" $(stop false zz) 0
exit $failed
