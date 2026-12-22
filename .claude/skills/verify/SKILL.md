---
name: verify
description: Build, test and smoke-check Fluxcord after a change. Use after editing any Java/pom/resource file, before saying a task is done, when asked "does it compile/work", or when the Stop hook reports unverified edits. Picks the cheapest Maven command that actually proves the change.
argument-hint: "[module|all] [--smoke]"
allowed-tools: Bash(mvn *) Bash(java -jar *) Bash(./build.sh *) Bash(cat *) Bash(ls *) Bash(grep *) Bash(tail *) Bash(touch *)
---

# Verify a change (Fluxcord)

Rule from AGENTS.md: **every source change is verified before the task is reported done**. A change that was not compiled and tested is not done. Report the real result, including failures.

## 1. Pick the scope

!`git status --short | head -30`

| Touched files | Minimum command |
|---|---|
| Only `fluxcord-api` | `mvn -q -pl fluxcord-core -am test` (reactor rebuilds api first) |
| `fluxcord-core` (main or test) | `mvn -q test -pl fluxcord-core` |
| One test class | `mvn -q test -pl fluxcord-core -Dtest=AudioMixerTest` (or `Class#method`) |
| A plugin (`plugins/*`, `examples/*`, `plugin-template`) | `mvn -q -pl <module-path> -am test` (e.g. `-pl plugins/music-plugin -am`; `-am` adds only the api, no plugin depends on core). Use `package` instead of `test` when you need the jar |
| Root `pom.xml`, shade config, resource filtering, anything cross-module, or before a commit | `mvn -q clean package` (full reactor, runs all tests) |

`-q` keeps output short; drop it when a failure needs the full log. Maven prints `BUILD SUCCESS` / `BUILD FAILURE` at the end — grep for it if output is long. Run in foreground; don't start background builds you then forget.

## 2. Read the result properly

- `COMPILATION ERROR` → fix the code, re-run. Never silence with `-Dmaven.test.skip`.
- `Tests run: N, Failures: F, Errors: E` → open `fluxcord-core/target/surefire-reports/<Test>.txt` for the stack trace.
- A test that already failed *before* your change: say so explicitly, don't hide it, don't "fix" it by deleting it without asking.
- Warnings about `Enable-Native-Access` / JDAVE natives on non-glibc hosts are expected; not a failure.

## 3. Smoke run (`--smoke`, or whenever runtime behaviour changed)

Compiling doesn't prove plugin loading, JDA wiring, command sync or storage. When the change touches boot, plugin lifecycle, commands, storage or audio:

0. **Private pre-check** (see `CLAUDE.local.md` if present): the local token may be shared with another running instance of the bot; make sure no other instance runs before starting one here.
1. Ensure `fluxcord-core/run/config.yml` exists with a real `discord.token` (git-ignored). Check presence without printing it (`grep -c "token:"`, or the token length via `awk`). If missing, **ask the user** — never invent or print a token.
2. Build what the run needs: `mvn -B -ntp -q -pl fluxcord-core -am package -DskipTests` (+ the plugin module if a plugin changed), then copy fresh plugin jars into `fluxcord-core/run/plugins/` (`plugins/music-plugin/target/music-plugin-*.jar` or the example jars).
3. Run **from `fluxcord-core/run/`**, with `shutdown` sent on stdin after the boot so the clean shutdown path is exercised too (Windows: `Stop-Process`/`taskkill` kill without running the JVM shutdown hook, so never judge the shutdown from them):
   ```bash
   cd fluxcord-core/run && mkdir -p logs
   ( (sleep 40; echo shutdown) | java -Dlogback.configurationFile=logback-dev.xml --enable-native-access=ALL-UNNAMED \
       -jar ../target/fluxcord-core-*-shaded.jar > logs/smoke.log 2>&1 )
   ```
   (`mvn -pl fluxcord-core exec:exec` starts the same thing in the foreground with the right working directory, but its stdin is not forwarded — use it for interactive runs, the jar for scripted ones.)
4. While it runs (in another shell, or by shortening the sleep loop): `curl -s localhost:8081/healthz`, `/readyz` (ok once fully started), `/version`.
5. Read `logs/smoke.log` ignoring `WARNING:` (JDK) and `DEBUG` lines. Expected sequence: `Loaded plugin: <id>` → `Synchronizing N global commands` → `Command service enabled` → `Plugin fully enabled: <id>` → `Started in X.Xs!` → `Global commands synchronized` → (after `shutdown`) `Shutting down...` → `Plugin fully disabled` → `Command service disabled` → `Goodbye!`. Any `ERROR`/stack trace or a missing `Goodbye!` is a finding. A missing `Started in` after ~30 s usually means a wrong token or a privileged intent not enabled in the developer portal.
6. Report what you observed (quote the relevant log lines and timings), not what you expected. Leave `run/` as you found it except `logs/`.

If a smoke run is impossible (no token, no network, another instance already running), state it plainly in the final message.

## 4. Docs-only change

If nothing under `src/`, `pom.xml` or resources changed, no build is needed: say so. The Stop hook only looks at the poms and `src/`. If it still blocks and no build is needed: `bash .claude/hooks/mark-verified.sh --no-build-needed`. After a background or redirected build, give it the log instead: `bash .claude/hooks/mark-verified.sh <log>`.

## Improvement loop (mandatory — see /skill-maintenance)
Before ending a task where this skill was used: fix anything above that turned out wrong; add a dated one-liner to **Learnings** for anything that cost time (measured timings, flaky tests, needed flags); delete entries that no longer hold. Keep this file < 500 lines.

## Learnings
- 2026-09-19: Initial version; commands taken from AGENTS.md / root pom (`defaultGoal` = `clean package`).
- 2026-09-20: Measured on the Windows workstation: full `mvn -B -ntp verify` ≈ 35-40 s warm; a single core test class ≈ 15 s (mostly Maven startup). `-ntp` silences the transfer-progress noise.
- 2026-09-20: IntelliJ holds locks on `target/` while it re-indexes/compiles (e.g. right after a `git stash`), making `mvn clean` fail with "Failed to clean project". Wait a few seconds or pass `-Dmaven.clean.failOnError=false`; never kill the IDE java processes.
- 2026-09-20: A test that passes alone but fails in the full suite is usually a race in production code, not test order — treat it as a bug (see `fluxcord-storage` learnings for the `FileDataStorage.close()` case).
- 2026-09-20: `exec:java` ignored `<workingDirectory>` (in-process goal): the bot started at the repo root and created `config.yml` + `logs/` there. Switched the pom to `exec:exec`; if stray `config.yml`/`logs/` appear at the root, that is the symptom. First measured smoke run: boot 4.5-5 s, 15 global commands synced, clean shutdown < 1 s.
- 2026-09-20: CI now runs `mvn -B -ntp verify` (`.github/workflows/ci.yml`) on push/PR; JaCoCo reports land in `**/target/site/jacoco/` (core coverage 9 % at start).
- 2026-09-20: The git remote is named `github` (not `origin`): `git push github develop`. `gh run watch <id> --exit-status` is a convenient way to wait for CI after a push.
- 2026-09-20: **A 0-byte `target/jacoco.exec` with a green build** means the surefire fork was killed before JaCoCo's shutdown hook ran: look for `target/surefire-reports/*.dumpstream` ("Surefire is going to kill self fork JVM. The exit has elapsed 30 seconds after System.exit(0)"). Cause here: a test read `System.in` (the real `ConsoleCommandService` inside `FluxcordRuntimeTest`), which is surefire's command channel. Never let production code under test touch `System.in`; inject the stream.
- 2026-09-22: In a plugin module, an incremental test-compile fails with `cannot access PluginDataStorageAdapter` / `cannot find symbol: method getLanguage()` / `CommandContext cannot be converted to CommandContext`, although the installed api jar contains those classes — the errors are a stale incremental state, not a missing dependency. Add `clean` to the plugin command of section 1.
- 2026-09-22: Application logging is **off during tests** (`src/test/resources/logback-test.xml` in core and music-plugin). Many tests exercise error paths on purpose, and their WARN/ERROR lines used to fill the build output — grepping a CI log for "ERROR" returned ~100 expected lines and hid the real failure. Turn them back on for a debugging session with `mvn test -Dfluxcord.test.log.level=DEBUG`. A genuine failure is in the surefire report, not in the console log.
- 2026-09-22: Mockito forbids **creating and stubbing a mock inside an ongoing `when(...)`**: `when(player.getPlayingTrack()).thenReturn(track("a"))` where `track()` itself stubs fails at runtime with `UnfinishedStubbingException`, pointing at the *setup* line of an unrelated test. Build the inner mock into a local first. Same trap with a helper returning a stubbed mock (`when(plugin.getLanguage()).thenReturn(languageAdapter())`).
- 2026-09-20: Coverage for SonarCloud is the aggregate `fluxcord-core/target/site/jacoco-aggregate/jacoco.xml` (api + core), built by `mvn verify -pl fluxcord-core -am`; the per-module `site/jacoco/jacoco.xml` shows api at 0 % by construction. SonarCloud itself is readable through the SonarQube MCP server (`search_sonar_issues_in_projects`, `search_files_by_coverage`, project key `FarmVivi_fluxcord`, branch `develop`) when the user has it configured.

- 2026-12-19: On the Linux workstation the remote is `origin`, Maven and JDK 25 are not installed (build in the `maven` image with
  `podman run --cpus 4`), and the plugin jar is `music-plugin-<version>.jar`, without the `-shaded` suffix. A containerised bot
  needs `--network host` to reach AI services that listen on localhost only.
- 2026-12-20: **Testing against a patched dependency without rebuilding it**: compile the one patched class and copy it into
  `<module>/target/test-classes`, which comes before the jars on the test classpath; run `test`, then delete it. A test expected to
  fail must fail with *its own* message: the first attempt here "failed" only because Maven was offline.
- 2026-12-20: Full `clean package` in a worktree with `podman run --cpus 2`: 1 min 52 s, 1459 tests.

## Known issues / open questions
- Confirm `mvn -q -pl fluxcord-core -am test` picks up api changes without a prior `install` (it should, same reactor).
- 2026-09-20: `java.lang.Error: Unresolved compilation problem` in a surefire run means the IDE (ECJ) wrote stale classes into `target/test-classes`; `rm -rf fluxcord-core/target/test-classes` (or a `clean`) before `mvn test -pl fluxcord-core`.
- 2026-09-20: `cannot access X / class file for X not found` while compiling core tests = the IDE (ECJ) overwrote `fluxcord-api/target/classes` or the `~/.m2` api jar is stale. Use `mvn -q test -pl fluxcord-core -am ...` (builds the api first) or `mvn -q install -pl fluxcord-api -DskipTests`. A running bot locks `fluxcord-core/target/*-shaded.jar`: stop it before `mvn clean`.

## Learnings (2026-09-26)
- **The smoke run earns its place.** 724 unit tests said nothing about two real i18n misses and a misleading log line; one local run with `DEBUG` surfaced all three. After adding commands to a plugin, grep the smoke log for `no translation for` — `PluginLanguageAdapter` warns on every miss since 2026-09-26 — and read the synchronised command count (`Synchronizing N global commands`).
- **Do not trust a log line's arrow.** `getString key='x' -> 'ns:x'` looked like a failed lookup for every plugin; it was the adapter printing the key it was *about to* look up. Read the code that emits a suspicious log line before concluding anything from it — and when a log invites that misreading, fix the log.
- **Assert on every scripted edit.** A `str.replace` that matches nothing returns the string unchanged and the script still prints "patched"; a test then fails for a reason that has nothing to do with the code. Every scripted replacement in a file must `assert` its pattern was found, or use the Edit tool.
- Writing Java character literals through a shell heredoc is a trap (`'''` arrives as `''`). Prefer a formulation that needs no escaping — `value.replace("''", "").contains("'")` instead of counting chars — or use the Edit tool.
- 2026-09-26 (Mockito in `fluxcord-api`): a module whose tests mock **its own** classes cannot use Mockito's default inline mock maker together with JaCoCo — both transform the same bytecode, and on JDK 25 the Byte Buddy agent's self-attach fails, so every mock errors with "Could not initialize inline Byte Buddy mock maker" under `verify` while passing under plain `test`. Fix: a `src/test/resources/mockito-extensions/org.mockito.plugins.MockMaker` file containing `mock-maker-subclass`. Cost: final classes and final methods can no longer be mocked, which is a nudge in the right direction anyway (use the real object over a mocked backend). Other modules are unaffected.
- 2026-09-26: a surefire run that dies with *"The forked VM terminated without properly saying goodbye"* is worth reading the dumpstream for before blaming the code: here it was `insufficient memory for the Java Runtime Environment` — the machine's commit charge was at 34 of 35 GB. Check `Get-CimInstance Win32_OperatingSystem` before debugging a phantom test failure.
- 2026-09-26 (flaky, caught by CI again): **`Mockito.reset(spy)` drops the stubs**, not just the recorded invocations. In `MusicManagerTest` a `reset` between two loads restored the *real* `loadItemOrdered`, whose asynchronous callback then queued a track behind the test's back — green locally, red on the faster runner. Almost every `reset` is avoidable: verify with a matcher specific to the call (`eq(query)`) and each invocation is counted on its own. Treat a `reset` in a test as a smell, and never reset a spy whose stubs are what make the test deterministic.
- 2026-09-27: **`mvn -pl plugins/<x> test` resolves `fluxcord-api` from `~/.m2`**, not from the working tree, so a plugin test can silently run against a stale api jar. It cost four confusing failures: `PcmAudio` equality and `toString` looked unimplemented because the installed snapshot predated them. Whenever a plugin test touches api types, use the section 1 command: `-am` puts the api in the reactor and leaves core out (measured 2026-12-22: 26 s for music, 32 s for ai-audio on 2 cores).
- 2026-10-30: **A full `mvn clean package` failed twice here with an impossible error** and succeeded on an immediate retry, unchanged: `fluxcord-api`'s *test* compilation could not read `fluxcord-api`'s own *main* class files, reporting `bad class file ... NoSuchFileException` and `cannot find symbol` for types whose 88 sources had just compiled in the same run. `mvn -pl fluxcord-api clean test` passed every time. The cause was not established (Windows, so a file lock or a scanner is the obvious suspect). **Retry the build once before believing a failure of this shape** - and do not report it as a test failure, because it is not one. A real failure reproduces.
- 2026-11-07: **Verifying only your own change while the tree holds someone else's WIP**: `git worktree add --detach "$TEMP/wt" HEAD`, `git diff -- <your files> | (cd "$TEMP/wt" && git apply --ignore-whitespace)`, build there, `git worktree remove --force`. Proves exactly what gets committed, without stashing the user's work. Commits hang (no output) when the signing key isn't in the agent: use `-c commit.gpgsign=false` straight away, with `</dev/null`.
- 2026-11-07: **Carving several commits out of one WIP tree, each verified.** `git add` exactly one commit's files, then `TREE=$(git write-tree)`, `C=$(git commit-tree $TREE -p HEAD -m check)`, `git worktree add --detach <dir> $C`, build there, `git worktree remove --force`. It proves the *staged* tree, which is precisely what the commit will contain - better than applying a diff, and it never touches the user's other work. When one verified tree holds two commits' worth of files, `git commit -o <paths>` carves them out one at a time without restaging. **And verify per commit, not once at the end**: a change that looks independent can be held back by its own test - "/converse start" compiled against `develop` but its test constructed a record the realtime block had not yet given a component, so it had to move last. A single build of the finished tree says nothing about that.
- 2026-11-07 (smoke run, two traps that each cost minutes): (1) In the **Bash/Git-Bash** shell, bare `java` resolves to the Oracle **Java 8** shim (`/c/Program Files (x86)/Common Files/Oracle/Java/java8path/java`), which precedes Adoptium on PATH — the run dies instantly with `Unrecognized option: --enable-native-access=ALL-UNNAMED`, which reads like a bad flag, not a wrong JDK. Always launch with `"$JAVA_HOME/bin/java"` (or the full Adoptium path), and check `java -version` before blaming the flag. (2) Plugin jars in `fluxcord-core/run/plugins/` are copied **by hand** — no build step does it. Compare their mtime with `target/*.jar` before every smoke run, and prove the new code is really inside with `unzip -p <jar> <Class>.class | grep -ac "<a new literal>"` rather than trusting the build.
- 2026-11-07: a readiness wait must also match the *failure* shapes, `Could not create the Java Virtual Machine` among them: the first wait loop only watched for `Invalid token|LoginException|Goodbye|FATAL|Caused by`, so a JVM that never started looked exactly like a slow boot and burned the full 90 s timeout.
- 2026-11-07: **Never replace a plugin jar while the bot is running** - the order is `shutdown` -> `Goodbye!` -> copy the jars -> restart, and it is not a hygiene preference. MEASURED: the music jar was overwritten under a live JVM; everything kept working until shutdown, where lavaplayer lazily loaded `PoolingHttpClientConnectionManager$2` out of a jar that was no longer the one its classloader had opened. `ZipException: invalid LOC header` -> `NoClassDefFoundError` thrown out of `MusicPlugin.onDisable`, which killed the **main** thread inside `FluxcordRuntime.stop()`. Discord was never disconnected, no `Goodbye!` was ever printed, and the non-daemon threads kept the JVM alive **for seven hours** still holding the Discord token - while the log went on printing a scheduler's DEBUG line every 30 s, so it looked like a perfectly healthy bot. Diagnosis: `grep -c Goodbye`, then `Get-CimInstance Win32_Process -Filter "Name='java.exe'"` and read the command lines to find the right PID (an IDE language server is also a `java.exe`). After the fix, the same `shutdown` on an untouched jar printed `Goodbye!` in under a second.
- 2026-11-07: **A test helper can lie about its name and hide behind a mock.** `ServicesTest.speaks(...)` fed `new byte[n]` - digital silence - into the transcription handler for months; the transcriber was a lambda, so it answered whatever the test wanted and nothing ever noticed. Adding a loudness gate in production broke all four tests that used it, which is how the helper was found out. When a test feeds synthetic audio to something that measures audio, the audio has to be plausible: a sine at a fifth of full scale, not zeros.
- 2026-11-07: **Prove a regression test by the absurd before trusting it.** Two tests for the stranded-shutdown fix passed the moment they were written, which proves nothing. Putting the production `catch` back to its broken form made both fail with the original error - that is the evidence. Cheap to do: copy the file, break it, run the one test class (`-Dtest=X -Dsurefire.failIfNoSpecifiedTests=false`), restore from the copy.
- 2026-11-07: **`mvn test` does not repackage.** After several rounds of `mvn test` in the main tree (and `package` runs inside throwaway worktrees), `plugins/*/target/*.jar` was still the build from before the session's code, so copying it into `run/plugins/` installed nothing new - caught only by `unzip -p <jar> <NewClass>.class`, which printed "filename not matched". Run `package` in the tree you are copying from, and keep proving the class is inside.
- 2026-11-07: **Backslashes are halved on the way into a `python - <<'EOF'` heredoc here**, even though the delimiter is quoted. A search string written `"...out.append('\n')..."` arrived in Python as a real newline, so the match silently failed and the script asserted with a count of 0 — twice, on the same file. Build the backslash instead: `BS = chr(92)`, then `"'" + BS + "n'"`. Or use the Edit tool for anything containing `\`. (The existing note about `'''` arriving as `''` is the same phenomenon.)
