---
name: fluxcord-plugin-system
description: Expert on Fluxcord's plugin engine in fluxcord-core - PluginManager, PluginClassLoader, PluginDescriptor/DependencyResolver, PluginConfiguration migration, PluginContextImpl, lifecycle states and hot reload. Use when touching plugin loading/enabling/disabling/reloading, classloader isolation, plugin.yml parsing, plugin config migration, or debugging "plugin not loaded / not disabled / resources leaked".
paths:
  - fluxcord-core/src/main/java/fr/farmvivi/fluxcord/core/plugin/**
  - fluxcord-api/src/main/java/fr/farmvivi/fluxcord/api/plugin/**
---

# Plugin system (core side)

For *writing* a plugin see `fluxcord-plugin-dev`; this skill is about the engine.

## Map
| File | Role |
|---|---|
| `core/plugin/PluginManager.java` (~960 lines) | implements `api.plugin.PluginLoader` + `Closeable`. Scans, loads, orders, enables, disables, reloads. Holds `plugins`, `classLoaders`, `pluginDescriptors`, `pluginJarPaths`, `failedPlugins` maps keyed by plugin **id**. |
| `core/plugin/PluginClassLoader.java` | `URLClassLoader`, child-first for classes/resources **except** `CORE_PACKAGES` (`fr.farmvivi.fluxcord.api`, `fr.farmvivi.fluxcord.core`, slf4j, `net.dv8tion.jda.api`, snakeyaml, gson, HikariCP, AWS SDK) which are parent-first. |
| `core/plugin/PluginDescriptor.java` | record from `plugin.yml`: `id, name, main, version, description, authors, dependencies, softDependencies`. |
| `core/plugin/DependencyResolver.java` | topological order from descriptors; `getMissingDependencies()` → those plugins are put in `failedPlugins`. |
| `core/plugin/PluginConfiguration.java` | extends `YamlConfiguration`; copies default `config.yml` from the jar to `plugins/<id>/config.yml`; `initializeMigration(plugin)` uses `Plugin.getMigrationClass()` or the plugin itself if it implements `ConfigurableMigrationPlugin`, driven by `config_version`. |
| `core/plugin/PluginContextImpl.java` | the `PluginContext` handed to `onLoad`: id/name/version, logger named after the id, every core service, data folder `plugins/<id>`, and (P5) the five plugin-scoped views `getCommands()/getPermissions()/getLanguage()/getStorage()/getBinaryStorage()` — built by `PluginManager` from the **descriptor** id/name because the plugin instance cannot answer `getId()` before `onLoad`. |
| `api/plugin/AbstractPlugin.java` | base class; `onLoad` keeps the context, logger, event manager and Discord API; `getCommands()/getPermissions()/getLanguage()/getStorage()/getBinaryStorage()` delegate to the context (a mocked context must stub them — see `TemplatePluginTest`). |
| `api/plugin/PluginLifecycle.java` | `DISCOVERED → LOADED → PRE_ENABLING → ENABLING → POST_ENABLING → ENABLED → PRE_DISABLING → DISABLING → POST_DISABLING → DISABLED`, plus `ERROR`. |

## Boot flow (called from `FluxcordRuntime.start`)
`loadPlugins()` = `scanPlugins()` (parse every `plugins/*.jar` plugin.yml) → resolver order → `loadPlugin(jarPath)` for each → `plugins.put(id, plugin)`.
`loadPlugin` per jar: new `PluginClassLoader` → instantiate `main` → fire `PluginLoadingEvent` → build `PluginConfiguration` + `PluginContextImpl` → `plugin.setLifecycle(LOADED)`; `plugin.onLoad(ctx)` → `pluginConfig.initializeMigration(plugin)` → `LanguageFiles.loadJar` + `loadFolder(plugins/<id>/lang)` into namespace = plugin id (the manager lower-cases namespaces) → fire `PluginLoadedEvent`.
Then, phase by phase over *all* plugins in dependency order: `preEnablePlugins()` (before JDA connects — plugins may still edit `JDABuilder`), `enablePlugins()`, `postEnablePlugins()` (sets `ENABLED`, fires `PluginEnabledEvent`). Each phase only touches plugins in the *previous* state. A failure (load or any phase) goes through `markFailed(id)` (P4): `ERROR`, `releaseResources`, and every *hard* dependant (transitively, via the descriptors) is failed the same way before its turn comes — soft dependants carry on. `getFailedPlugins()` lists them.

Shutdown: `close()` = `preDisablePlugins()` → `disablePlugins()` → `postDisablePlugins()` → `cleanupResources()` (unregister event listeners, close classloaders, clear maps).

## Gotchas / invariants
- **Two lifecycle paths, one implementation** (P1 done 2026-09-20): the phased `*Plugins()` methods (boot/shutdown, needed for the pre-connect/post-connect split) and `enablePlugin()`/`disablePlugin()` (reload) both go through `executeLifecyclePhase`, `markEnabled`, `markDisabled` and `releaseResources` (events, permissions, audio, commands). Add new per-plugin cleanup to `releaseResources` only.
- `reloadPlugins()` (all) disconnects and reconnects JDA; it relies on `DiscordAPI.connect()` being re-entrant.
- Plugin classloader is closed on reload/shutdown; any thread or directly added JDA listener the plugin left behind keeps the old classes alive (leak + `ClassCastException` on reload). `releaseResources` removes JDA listeners added with `addDiscordListeners`; one added straight to the builder or to `JDA` is the plugin's to remove in `onDisable`.
- `PluginContext` no longer exposes the shared `LanguageManager`/`DataStorageManager`/`BinaryStorageManager`/`PermissionManager`/`CommandService` (removed 2026-09-20 after P5); it keeps `EventManager`, `DiscordAPI`, `AudioService`, `Configuration`, `PluginLoader` and the five scoped views. Escape hatches: `getCommands().getCommandService()`, `getLanguage().getLanguageManager()`. `AbstractPlugin` fields are down to `context`, `logger`, `eventManager`, `discordAPI`; its scoped getters are named like the context's (`getCommands()` …, the old `getPluginXxx()` names are gone).
- `PluginConfiguration` ignores the manager's `pluginsFolder`: it resolves `plugins/<id>/config.yml` from `-Dplugins.dir` / `DISCORD_PLUGINS_DIR` / cwd `plugins`, while `PluginContext.getDataFolder()` uses the manager's folder. Same place only because `Fluxcord` passes `new File("plugins")`.
- `System.exit` is never called here (only in `Fluxcord`); errors are logged and the plugin goes `ERROR`. Check the log line `Plugin loading complete: X loaded successfully, Y failed`.

## Testing
- Covered: `PluginConfigurationTest`, `PluginDescriptorTest`, `DependencyResolverTest`, `PluginClassLoaderTest`, **`PluginManagerTest`** (11: boot phases, dependency order, missing dep, bad jars, phase failure → ERROR, lifecycle events, veto, reload, shutdown order). Fixtures in `core/testing`: `PluginJars.plugin(dir, id, extraYaml)` builds a real jar whose main is `com.example.fixture.FixturePlugin` (extends `AbstractPlugin`), and `PluginCalls` records phases — it lives in a **core** package so the child loader shares it (a fixture-package recorder would be a different class per loader). `-Dfixture.fail=id:phase` makes a phase throw. Tests must set `plugins.dir` (see gotcha below).
- Smoke: `/verify --smoke` with the example plugins (`examples/plugins/*`) copied into `fluxcord-core/run/plugins/`.
- Fixture classes must live outside `fr.farmvivi.fluxcord.{api,core}`, which are always parent-loaded. Reading a jar resource through `url.openStream()` caches the `JarFile` and keeps the jar locked on Windows: use `setUseCaches(false)`.

## Improvement loop (mandatory — see /skill-maintenance)
Verify what you used against the code, fix or delete wrong lines, add dated **Learnings**, prune resolved **Known issues**. Keep < 300 lines.

## Learnings
- None newer than the body.

## Known issues / open questions
- A plugin jar that bundles api classes is accepted silently; harmless, since the api is parent-loaded.
