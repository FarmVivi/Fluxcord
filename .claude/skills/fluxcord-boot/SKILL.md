---
name: fluxcord-boot
description: Expert on Fluxcord's core boot, configuration, Discord connection and permissions - Fluxcord.main static bootstrapper and shutdown hook, CoreConfiguration/YamlConfiguration (config.yml, config_version migration), JDADiscordAPI (JDABuilder intents/cache, presences, DAVE), SimplePermissionManager (PermissionDefault TRUE/FALSE/OP/NOT_OP, storage-backed overrides), HealthServer, Docker/entrypoint. Use when changing startup order, service wiring, config keys, intents, presence, permissions/operators, health endpoints or containers.
paths:
  - fluxcord-core/src/main/java/fr/farmvivi/fluxcord/core/Fluxcord.java
  - fluxcord-core/src/main/java/fr/farmvivi/fluxcord/core/FluxcordRuntime.java
  - fluxcord-core/src/main/java/fr/farmvivi/fluxcord/core/config/**
  - fluxcord-core/src/main/java/fr/farmvivi/fluxcord/core/discord/**
  - fluxcord-core/src/main/java/fr/farmvivi/fluxcord/core/permissions/**
  - fluxcord-core/src/main/java/fr/farmvivi/fluxcord/core/health/**
  - fluxcord-api/src/main/java/fr/farmvivi/fluxcord/api/permissions/**
  - fluxcord-core/src/main/resources/config.yml
  - Dockerfile*
  - entrypoint.sh
---

# Boot, config, Discord connection, permissions

## `Fluxcord.main` → `FluxcordRuntime` (core/Fluxcord.java, core/FluxcordRuntime.java)
- `Fluxcord` keeps only the statics read elsewhere: `NAME`, `VERSION`, `PRODUCTION = !VERSION.contains("-SNAPSHOT")` (from Maven-filtered `project.properties`; used by `VersionCommand`, `JDADiscordAPI` default activity, health `/version`). `main`: `CoreConfiguration(baseDir/config.yml)` → `CoreSettings.from(config, baseDir)` (any `ConfigurationException` → exit 1) → `new FluxcordRuntime(baseDir, settings, new JDADiscordAPI(settings.token()))` → shutdown hook (`runtime::stop`, thread `Fluxcord-Shutdown`) → `startHealthServer(HEALTH_PORT|8081)` → `start()` (failure → `stop()` + exit 1) → `awaitShutdownRequest()` → `stop()` → `System.exit(0)`. `System.exit` exists only in `main` and the static initialiser.
- `FluxcordRuntime(baseDir, CoreSettings, DiscordAPI[, InputStream consoleInput])` constructor (no I/O towards Discord): `plugins/` folder → `SimpleEventManager` → `SimpleLanguageManager(settings.defaultLocale(), events)` + `LanguageFiles.loadFolder(…, "core", baseDir/lang)` → `StorageFactory(settings.dataStorage())` / `BinaryStorageFactory(settings.binaryStorage())` → `SimplePermissionManager(events, storage, settings.operators())` → `AudioServiceImpl(events, settings.audio())` → `SimpleCommandService(..., settings.commands(), storage)` + `setShutdownHandler(runtime::requestShutdown)` → `ConsoleCommandService` → `PluginManager(all services)`. Throws on a storage backend failure.
- `start()`: `loadPlugins` → `preEnablePlugins` → `discordAPI.connect().join()` → `setStartupPresence` → `commandService.setJDA` + console `setJDA` + `permissionManager.setGuildOperatorResolver(isGuildOperator)` → `enablePlugins` → `commandService.enable()` → `postEnablePlugins` → console `start()` → `setDefaultPresence` → health ready. Not reentrant (`IllegalStateException`); a failed connect propagates (`CompletionException`) and the caller runs `stop()`.
- `stop()`: at most once (`AtomicBoolean`), never throws, safe half-started: `pluginManager.close()` → `commandService.disable()` → console stop → `disconnect().join()` → `eventManager.shutdown()` → storages `close()` → health stop.
- `PluginConfiguration` still resolves `plugins/<id>/config.yml` from the `plugins.dir` system property / `DISCORD_PLUGINS_DIR` / cwd `plugins` — not from the runtime's `baseDir`; tests set the property (see `FluxcordRuntimeTest`, `PluginManagerTest`).

## Configuration (`core/config`)
`YamlConfiguration` (snakeyaml, dotted keys `getString/getInt/getBoolean/getStringList`, `set`, `save`, `reload` — a YAML syntax error surfaces as `ConfigurationException`) ← `CoreConfiguration` adds `config_version` + `validateConfiguration()` + migration (legacy files without version are treated as 0). **`CoreSettings.from(config, baseDir)`** (B3) reads every core key once into records — `token`, `defaultLocale`, `Commands(defaultPrefix, help, version, shutdown, perm)`, `operators`, `DataStorage(type FILE|DB, fallback, fileFolder, debounceMs, Database(url, username, password, tablePrefix, maxPoolSize?, autoCommit?))`, `BinaryStorage(type FILE|S3, fallback, fileFolder, S3(...))`, `AudioSettings` — validates (token placeholder, unknown backend, DB URL, S3 required keys) and resolves relative folders against `baseDir`. Services take the sub-record; the key strings exist only in `CoreSettings` and the default `config.yml`. To add a key: `config.yml` + `CoreSettings.from` + the record + `CoreSettingsTest`. Plugin configs reuse `YamlConfiguration` via `PluginConfiguration` (see `fluxcord-plugin-system`). Tests: `CoreConfigurationTest`, `CoreSettingsTest`.

## Discord (`core/discord/JDADiscordAPI`)
Builds `JDABuilder.createDefault(token)` with intents `GUILD_MEMBERS, GUILD_PRESENCES, GUILD_MESSAGES, GUILD_MESSAGE_REACTIONS, GUILD_VOICE_STATES, MESSAGE_CONTENT` (three privileged ones — must be enabled in the Discord developer portal or connect fails) and cache flags; `configureDaveSession()` (see `fluxcord-audio`). Exposes `getBuilder()` (mutable until `connect()`), `getJDA()`, `connect()/disconnect()` futures, and three presences (startup/default/shutdown) with activity + status. `reloadPlugins()` in `PluginManager` calls `disconnect()` then `connect()` again — the builder must still be usable after a first connect.

## Permissions (`core/permissions/SimplePermissionManager`, api `permissions/*`)
- `Permission(name, description, PermissionDefault)`; plugins register in `onPreEnable` via `getPermissions().registerPermission(...)` (name convention `<pluginId>.<node>`, see `MusicPlugin.permissionKey`).
- `hasPermission(userId, guildId, name)`: explicit override from storage (user-guild then user scope, cached), else the permission's default: `TRUE`/`FALSE`, `OP` → `isOperator(userId, guildId)`, `NOT_OP` → inverse.
- Operators (B1, done 2026-09-20): global = `permissions.operators` in config.yml (no runtime list: `/op` was dropped 2026-09-20, operators are managed in the file + Discord roles); guild-level = owner or `ADMINISTRATOR` member, via `setGuildOperatorResolver` installed by `FluxcordRuntime` after connect (JDA cache, no REST). `OP`/`NOT_OP` defaults are evaluated live with the guild id; only stored overrides are cached (`Optional` per key). `shutdown` is gated on `isOperator` (its old unregistered `discobocor.admin.shutdown` permission made it console-only).
- `/perm set|unset|list|nodes` (`commands.system.perm`, operators only): stored per-user overrides, scope `guild` (default on Discord) or `global`; `PermissionManager.unsetPermission` added for it.
- Unregistered permission name → `false` unless a stored override exists.
- Fires `PermissionCheckEvent` (cancel + `setResult` to force an answer without storage) / `PermissionChangeEvent` (old/new value); `unregisterPermissions(plugin)` on disable.
- Results are cached per user (and per user-guild for stored overrides) with no TTL; `setPermission`/`clearPermissions` update the cache, and since 2026-09-20 register/unregister invalidate the cached results of that permission (a reloaded plugin with another default was ignored before). External storage edits need `clearCaches()`. Tests: `SimplePermissionManagerTest` (12, in-memory `DataStorage`).

## Containers
`Dockerfile` (multi-stage, `mvn -T1C -DskipTests package`, Ubuntu-based runtime for glibc ≥ 2.38), `Dockerfile.buildkit*`, `Dockerfile.optimized`; `entrypoint.sh` installs bundled plugin jars into `/app/plugins` according to `INSTALL_PLUGINS`, `INSTALL_EXAMPLES`, `AUTO_UPDATE_PLUGINS`. `docker-compose.yml` for local runs. Health probes should hit `/readyz`.

## Improvement loop (mandatory — see /skill-maintenance)
Verify what you used against the code, fix or delete wrong lines, add dated **Learnings**, prune resolved **Known issues**. Keep < 300 lines.

## Learnings
- 2026-09-19: Initial audit.
- 2026-09-20: Tests added: `YamlConfigurationTest`, `EnvAwareYamlConfigurationTest` (protected `lookupEnv`/`lookupEnvValues` seams replace the environment), `HealthServerTest` (`HealthServer(0)` + `getPort()` for an ephemeral port). snakeyaml resolves YAML 1.1 booleans (`yes`/`on`) itself; `getString` on a section returns `Map.toString()` instead of failing.
- 2026-09-20: Shutdown is driven by the **main thread**: `FluxcordRuntime.requestShutdown()` (installed as the `shutdown` command handler) releases the latch, main runs `stop()` (once) then `System.exit(0)`; the JVM hook (`Fluxcord-Shutdown`) calls `stop()` for SIGTERM/Ctrl+C. `ShutdownCommand` replies, waits 1 s, then requests. Before: `System.exit` from a daemon thread inside a slash-command executor left the JVM alive with logging dead and Discord showing "the application did not respond" (never fully explained — no thread was blocked in the dump).
- 2026-09-20: `SimplePermissionManagerTest` (14). Earlier the guild-scoped check fell back to the global default resolution (guild id lost) and default-derived results were cached forever; both gone with the B1 rewrite.

- 2026-09-20 (B2): `FluxcordRuntime` replaces the static bootstrapper; `FluxcordRuntimeTest` boots a real engine (fixture plugin jar, FILE storage in a temp dir, mocked `DiscordAPI` + `JDA` with status `LOADING_SUBSYSTEMS` so `commandService.enable()` skips the slash sync, health server on port 0). `ConsoleCommandService.start()` reads `System.in` on a daemon thread — **not** harmless under surefire: it steals the fork's exit handshake (30 s hang, JVM killed, empty `jacoco.exec`). Since 2026-09-20 evening the test uses `FluxcordRuntime(baseDir, settings, discordAPI, InputStream.nullInputStream())`.

- 2026-09-20: `ConsoleCommandService(commandService, InputStream)` is the test seam for the stdin loop (`ConsoleCommandServiceTest`); `stop()` only flips the flag and shuts the executor down, the blocked `readLine` ends at EOF.

- 2026-10-03: `HealthServer` binds with `SO_REUSEADDR` (`new ServerSocket()` + `setReuseAddress` + `bind`,
  because `new ServerSocket(port)` binds in the constructor and is therefore too late to set it). Right for
  the fixed production port — the kubelet probes `/healthz` every few seconds, so a container restarting
  quickly finds TIME_WAIT sockets on 8081 and binding over those is what the option is for — and any future
  listening socket here wants the same three lines.
- 2026-10-03: **but that was not why CI was red**, and the wrong fix shipped first with a commit message
  asserting it was. `HealthServerTest` proved `stop()` had released the port by re-binding it; the server
  runs on an *ephemeral* port, so the kernel is free to hand it to anything the instant it is released,
  including the test JVM's own outbound HTTP connections. Adding the option to both sides and failing again
  is what ruled TIME_WAIT out. Never assert that a just-released ephemeral port can be re-bound; assert the
  observable behaviour instead.

## Known issues / open questions
- Hygiene: `YamlConfiguration.save()` (snakeyaml dump) drops every comment of `config.yml`; since B3 the core only calls it on config migration (`setPrefix` global is in-memory now). Characterized by `YamlConfigurationTest.saveDropsComments`.
- Presence config keys and intent list are hardcoded in `JDADiscordAPI`; plugins needing extra intents must add them in `onPreEnable`.
- `PluginConfiguration` is still cwd/`plugins.dir`-relative (storage folders are resolved against `baseDir` since B3).
- 2026-12-20: `core/metrics`: `PrometheusMetrics` (registry, one scope per plugin, guards against bad labels and too many series) behind the API's `Metrics`; `CoreMetrics` for the engine's own. Served by `HealthServer` on `/metrics`, switched by `metrics.*`. The Prometheus library stays in the core, never in the API.
- 2026-12-20: `LOG_FORMAT=JSON` includes `logback-console-JSON.xml` instead of `-TEXT`, written by our own `JsonLogEncoder`: Logback's puts the key-value pairs in an array, which Loki cannot read by name.
