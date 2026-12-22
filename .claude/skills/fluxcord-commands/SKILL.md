---
name: fluxcord-commands
description: Expert on Fluxcord's unified command system - Command/CommandBuilder/CommandContext API, SimpleCommandService, registry, slash/text/console parsers, JDA slash-command sync, cooldowns, permissions check, system commands (help/version/shutdown), per-guild prefixes. Use when adding or changing commands, options/autocomplete, subcommands, replies/deferral, command sync problems ("command not showing in Discord"), prefix handling or the console.
paths:
  - fluxcord-core/src/main/java/fr/farmvivi/fluxcord/core/command/**
  - fluxcord-core/src/main/java/fr/farmvivi/fluxcord/core/console/**
  - fluxcord-api/src/main/java/fr/farmvivi/fluxcord/api/command/**
---

# Command system

One `Command` model serves three front-ends: Discord slash commands, prefixed text messages, and the console (stdin).

## Map
| File | Role |
|---|---|
| `api/command/Command.java`, `CommandBuilder.java`, `CommandContext.java`, `CommandResult.java`, `CommandService.java`, `CommandRegistry.java` | public contract. `CommandBuilder` has `name/description/category/group/permission/translationKey/alias(es)/guildOnly/guilds/enabled/cooldown`, typed options (`stringOption`, `integerOption` with choices/validator/autocomplete/min-max, `booleanOption`, `userOption`, `channelOption`, `roleOption`, ...), subcommands, and `executor`. |
| `api/command/option/OptionType.java` | enum mirroring JDA's `OptionType` (renamed from `OptionType2` on 2026-09-20; `getJdaType()` gives the JDA constant). |
| `api/command/PluginCommandAdapter.java` | per-plugin façade (`registerCommand`, `unregisterAll`, `getPrefix(guildId)`, sync helpers). |
| `core/command/SimpleCommandService.java` (~600 lines) | the façade: registry, parsers list, prefixes, JDA sync (`synchronizeCommands` → global + per-guild `updateCommands`, debounced after boot), `enable()`/`disable()`, `processCommand(jdaEvent)` → `dispatch`, autocomplete, system commands. |
| `core/command/CommandExecutor.java` | the execution pipeline: gating (service enabled → command enabled → guild-only → permission → cooldown → cancellable `CommandExecuteEvent`), execution, cooldown map, metrics, `CommandExecutedEvent`. Console (`ctx.getUser() == null`) skips guild/permission/cooldown. Refusals return a localised error result and are not counted. |
| `core/command/SlashCommandDataMapper.java` | command model → JDA `CommandData` (lower-cased names, bounds/choices/autocomplete/file types on top-level **and** subcommand options, `DefaultMemberPermissions.DISABLED` when the command has a permission, contexts from `guildOnly`). |
| `core/command/SimpleCommandRegistry.java` | flat maps name→command, alias→command, plugin→commands. Global namespace: a second `play` (or a name equal to an existing alias) is refused with an ERROR naming both owners and `register` returns false; an alias collision only skips the alias (warn). |
| `core/command/SimpleCommand.java`, `SimpleCommandBuilder.java`, `SimpleCommandContext.java`, `option/SimpleCommandOption.java` | implementations. |
| `core/command/CommandMessageBuilder.java` (~180 lines) | composes a reply (content, `info/success/warning/error` embeds with translated titles, components) within Discord's limits; `replyNow()` hands `build()` (null when empty) to the `ReplyTarget` of the event. |
| `core/command/reply/{ReplyTarget,InteractionReplyTarget,MessageReplyTarget,ConsoleReplyTarget}.java` | one transport each (C5): interaction = initial reply / `deferReply` when `deferred` / `editOriginal` once acknowledged / zero-width placeholder deleted when empty; text = `message.reply`, ephemeral emulated by deleting the reply (+ the trigger if MESSAGE_MANAGE) after 1 min; console = `[CONSOLE]` lines (`ConsoleReplyTarget.render`). |
| `core/command/parser/{Slash,Text,Console}CommandParser.java` + `CommandParser` | `canParse(event)` / `isCommandInvocation(event)` / `extractCommandName` / `parse(event, command)` → `CommandContext`. `ConsoleCommandParser` wraps a synthetic `parser/event/ConsoleCommandEvent`. Text and console share `parser/PositionalArguments` (`split` with quotes, `assign` tokens → options in declaration order: trailing STRING absorbs the rest, a failed required option throws, a failed optional one is treated as omitted and its token moves to the next option). |
| `core/command/listener/CommandListener.java` | JDA `ListenerAdapter`: `onSlashCommandInteraction`, `onMessageReceived` → `service.processCommand(event)`; `onCommandAutoCompleteInteraction` → `service.handleAutocomplete(event)`. |
| `core/command/system/{Help,Version,Shutdown,Perm,Leave}Command.java` | built-ins, toggled by `commands.system.*` in `config.yml`, registered once in `enable()`. |
| `core/console/ConsoleCommandService.java` | single thread reading `System.in`, forwards lines to the command service. |

## Flow
Boot: `FluxcordRuntime` creates the service (needs `eventManager, languageManager, permissionManager, settings.commands(), dataStorageManager`) → plugins register commands in `onEnable` → `commandService.setJDA(jda)` after connect → `enable()` registers `CommandListener`, system commands, and does one immediate `synchronizeCommands()` if JDA is `CONNECTED`. Registrations after boot go through a `Debouncer` (`scheduleDebouncedSync`, `SYNC_DELAY_MS`) so hot-reloaded plugins don't spam Discord.

Execution: `processCommand(event)` gives the event to the first parser whose `canParse` + `isCommandInvocation` match (`dispatch`): extract name → registry lookup (name, then alias; unknown → debug log, silent) → `parse` (a `CommandParseException` = missing/invalid option → ephemeral `commands.messages.parse_error` reply through `CommandMessageBuilder` directly, no context exists yet) → `CommandExecutor.execute`.

Replies: a refused or failed execution is answered with `context.replyError(result.getErrorMessage())` unless the command already replied itself (`CommandContext.hasReplied()`, e.g. its own usage message) — first reply on a fresh interaction, edit of the "thinking…" placeholder when the command deferred, message/console line otherwise. Success replies are the command's job. A command that neither replies nor defers within 3 s makes Discord show "The application did not respond".

Prefix: default from `commands.default-prefix`; per-guild override stored via `DataStorageManager` guild storage key `commands.prefix`.

## Gotchas
- Command names are global across plugins (C4 decision: refuse collisions loudly, no prefixing); the `group`/`category` fields don't namespace them.
- `i18n` keys for messages live in core `lang/*.yml` under `commands.messages.*` (`system_disabled`, `disabled`, `guild_only`, `permission_error`, `cooldown`, `execution_cancelled`, `execution_error`); the service uses `ctx.getLocale()`.
- `synchronizeCommands` silently no-ops when JDA isn't `CONNECTED` — the usual cause of "my command doesn't show up" after a reload.
- Guild-scoped commands (`guilds(...)`) are synced per guild; global ones take up to an hour to propagate on Discord's side — use guild scope while developing.
- api `OptionType` ↔ JDA `OptionType` conversion is `OptionType.getJdaType()` (used by `SlashCommandDataMapper`); attachment file types go through `toFileType`.

## Testing
- `SimpleCommandRegistryTest`, `CommandAutocompleteTest`, `CommandExecutionTest` (gating, cooldowns, events, metrics, and the reply contract of `processCommand` with mocked `SlashCommandInteractionEvent`s — errors are embeds: capture `reply("").addEmbeds(...)`), `SlashCommandDataMapperTest`, `SubcommandRoutingTest`, `CommandMessageBuilderTest` (the three transports with mocked JDA actions; console captured through `System.setOut`). `TextCommandParserTest` (9: prefix per guild, quotes, trailing string option takes the rest of the line, users/channels/roles by mention/id/name, mentionable fallback, attachments). `HelpCommandTest` (6) and `PermCommandTest` (4) drive the system commands through the real service on the console transport (`System.setOut` capture, `SimpleLanguageManager` real strings). `ConsoleCommandParserTest` (7) and `SimpleCommandContextTest` (4, `matchesType` per option type, validation, reply flags).
- Test setup: `jda.getStatus()` must **not** be `CONNECTED` in unit tests or `enable()` calls `jda.updateCommands()` (NPE on a plain mock); `LanguageManager.getString(locale, key, Object...)` is a varargs method — stub with `any(Object[].class)` and read `inv.getArguments()`.
- Smoke: register a guild-scoped test command in an example plugin and check the sync log + Discord UI.

## Improvement loop (mandatory — see /skill-maintenance)
Verify what you used against the code, fix or delete wrong lines, add dated **Learnings**, prune resolved **Known issues**. Keep < 300 lines.

## Learnings
- 2026-12-20: `CommandBuilder.details(String)` / `Command.getDetails()` explain how a command works beyond Discord's
  100 characters (shown by `/help`, read by the voice agent). `CommandService.describeState(plugin, guild -> line)` /
  `getStates(guild)` let a plugin say in one line what its commands act on right now; it is dropped once the plugin
  has no command left. All default methods, so nothing existing breaks. `SimpleCommand` gained a component.
- 2026-10-03: **A command must never ask how it was invoked.** `/play` and `MusicManager` resolved the caller
  by `instanceof` on `getOriginalEvent()` (slash, message, else null), so a modal, a console line or a call
  made on somebody's behalf resolved to nobody and the command refused with "not in a voice channel". Fixed by
  `CommandContext.getMember()` — a default method reading the event first, then `guild.getMemberById` from the
  cache (never REST: a command may run on a thread that cannot wait). Grep for `getOriginalEvent()` before
  trusting any command with a new front-end; `HelpCommand` is the legitimate case, since it keys the *reply
  style* off the front-end rather than the caller.
- 2026-10-03: `executeCommand(Command, CommandContext)` is on the `CommandService` contract now, so anything
  can invoke a command through the whole pipeline (gating, permission, cooldown, `CommandExecuteEvent`,
  metrics). The invariant that makes it safe: **`getUser() == null` means console and skips every check**, so a
  context acting on somebody's behalf must return that person's real user. `ai-audio-plugin`'s
  `AiCommandContext` is the worked example, and it also shows the other half — replies captured instead of
  sent, so the caller decides what happens to them.

- 2026-09-19: Initial audit; option-builder method list above is partial — read `CommandBuilder.java` for the full set before documenting an option type.
- 2026-09-20: `SimpleCommandRegistryTest` (11): alias removal was not owner-checked (fixed). C3 done: `AutocompleteProvider<T>` / `AutocompleteContext` in api (`CommandOption.getAutocompleteProvider()` now returns the provider type; the `Function<String,…>` builder overload is a default method adapting it), `SimpleCommandService.suggest(...)` is package-private for tests, `handleAutocomplete` caps at 25 and answers empty on provider exceptions. Console parser resolves `USER` options from a numeric ID via `jda.getUserById` then `retrieveUserById().complete()`. System commands `perm` (operators only) and `shutdown` check `PermissionManager.isOperator` in their executor instead of `.permission(...)` (system commands have no plugin to register a permission with).

- 2026-09-20 (C1/C2): `CommandExecutor` + `SlashCommandDataMapper` extracted; `dispatch` replaces the nested parser loop. Two real bugs fixed: a slash command refused by permission/cooldown/guild-only got no reply at all (only deferred failures were answered), and subcommand options were synced as bare `OptionData` (no choices/bounds/autocomplete).

- 2026-09-20 (C6): subcommands are routed inside `parse` (`CommandParser.selectSubcommand`), so `context.getCommand()` is the subcommand and `dispatch` executes that. `SimpleCommand` is a record: the parent↔child cycle goes through the mutable `SimpleCommand.ParentLink`, set by `SimpleCommandBuilder.linkParents` after the parent is built (a `withEnabled` copy of the parent leaves children pointing at the original — equal data, fine). Permission/guild-only inherit from ancestors (`CommandExecutor.effectivePermission/isGuildOnly`); cooldowns keyed by `getFullName()`.

- 2026-09-20 (C5): `MessageCreateBuilder.build()` throws on an empty message, so an empty reply travels as `null` to the target. `InteractionCommandContext` (a second, unused `CommandContext` for modals) was dead code — the music plugin has its own `ModalCommandContext`.

- 2026-09-20: text commands — the last STRING option now absorbs the remaining words (`!play never gonna give you up`); before, only the first word was taken unless quoted.

- 2026-09-20 (sonar pass): slash sync is covered by `CommandSynchronizationTest` (mock `CommandListUpdateAction`, explicit stubs on `addCommands(anyCollection())` and `submit()`); `SlashCommandParserTest` reads every option type from mocked `OptionMapping`s. `DiscordLocale.UNKNOWN` must be compared as the enum (its `Locale` has language `unknown`).
- 2026-09-20 (coverage): text/console options are positional, so a command whose first option is not the one users type first breaks (`perm list <id>`, `help <category>`); both commands now reinterpret the first slot. `SimpleCommandRegistry.getCategories()` keeps the plugin's spelling (case-insensitive set).
- 2026-10-30: `CommandContext` gained `getAttachedChannel()` (a `default` method, like `getMember()`). **The distinction a new command has to get right:** `getChannel()` is what the invocation carried and is right for answering the caller; `getAttachedChannel()` is the only one safe to *keep* and write to after `execute` returns. Since JDA 6.7.0 and Discord's channel obfuscation (mandatory 2026-11-16), an interaction in a channel the bot cannot see carries a detached snapshot whose `sendMessage`/`editMessage` throw `ObfuscatedChannelException` - so storing `getChannel()` moves the failure to a scheduler thread minutes later. The default trades a detached snapshot for the guild's cached channel when there is one, and is empty when there is nowhere to write; `/transcribe` refuses on empty, `/converse` degrades, `MusicCommand.player` just does not anchor. Pinned by `CommandContextChannelTest`.
- 2026-10-30: **A mocked `CommandContext` runs none of the interface's default methods** - Mockito answers `Optional.empty()` for `getAttachedChannel()` and `getMember()`, so a command reads them as "nobody" / "nowhere". Stub them together with the thing they derive from (see `AiAudioCommandsTest.answersChannel`), or the test fails for a reason that has nothing to do with the code. The reusable stub for testing the defaults themselves is `fluxcord-api`'s test-scope `StubCommandContext`.

## Known issues / open questions
