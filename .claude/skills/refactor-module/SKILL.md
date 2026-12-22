---
name: refactor-module
description: Run one refactoring "chantier" on a Fluxcord subsystem (plugin lifecycle, commands, events, storage, i18n, audio, boot) safely - characterization tests first, small verified steps, plan kept up to date. Use when asked to refactor, clean up, restructure, de-duplicate or fix design problems in a module, or to pick the next item from docs/refactoring-plan.md.
argument-hint: "[plan-item-id or module name]"
---

# Refactor a module — working protocol

Context: v3 (`develop`) was largely generated with Codex and never fully tested. Code "works-ish" and systems are inconsistent with each other. The main risk of a refactor here is silently changing behaviour nobody ever verified. This protocol keeps that risk low.

Target: **$ARGUMENTS** (if empty: propose the highest-priority unchecked item from the plan and ask).

## 0. Load the domain expert
Invoke the matching reference skill first: `fluxcord-plugin-system`, `fluxcord-commands`, `fluxcord-events`, `fluxcord-storage`, `fluxcord-i18n`, `fluxcord-audio`, `fluxcord-boot`, `fluxcord-plugin-dev`. Read its *Known issues* — the chantier probably starts there.

## 1. Scope & decisions (decide what is clear, ask what is not)
- Read the item in `docs/refactoring-plan.md`. Restate the goal, the files involved, and what is explicitly **out of scope**.
- Compare the possible designs (API break vs. compatibility shim, keep/delete a feature, naming). If one is clearly best, take it and say so in the final message; otherwise **ask the user with AskUserQuestion** before coding, with your recommendation. For `fluxcord-api`, count plugins outside this repo as users of the API, and report any break.
- Check who calls what: `grep -rn` across `fluxcord-core`, `plugins/`, `examples/`, `plugin-template/` and `docs/`. Docs and the template are consumers too.

## 2. Characterize before changing
- Write (or extend) JUnit 5 + Mockito tests in `fluxcord-core/src/test` that pin the *current* observable behaviour you intend to keep. Run them green **before** touching production code.
- If the current behaviour is a bug (e.g. resources not released), write the test for the *intended* behaviour, watch it fail, then fix.
- Prefer testing through the `fluxcord-api` interfaces over internals so the test survives the refactor.

## 3. Change in small verified steps
- One conceptual step at a time (extract class, rename, remove a duplicate path...). After each: `/verify` (at least the module tests).
- Keep old + new paths alive for one step at most; delete the old one within the same chantier — the goal is *less* code. Don't leave `*2`, `Legacy*`, duplicate `Simple*` classes behind.
- Consistency rules to apply while you are in there:
  - identity: plugins are keyed by `id` (from `plugin.yml`), never by display `name`;
  - whatever `onEnable` acquires is released on disable/reload (events, commands, permissions, audio, JDA listeners, classloader);
  - user-facing strings via `lang/*.yml` keys; new log messages in English;
  - no new static singletons; services flow through constructors / `PluginContext`;
  - don't add `if (service != null)` guards for services that are always injected — fix construction instead.
- Update `docs/*.md`, `plugin-template` and `examples/` when an API or a documented behaviour changed.

## 4. Finish
- `/verify all` (full reactor) and, if runtime behaviour changed, a `--smoke` run.
- Update `docs/refactoring-plan.md`: tick the item, note what was deliberately left, add new items you discovered (don't fix drive-by issues silently — list them).
- Run the improvement loop of every skill you used (`/skill-maintenance`).
- Final message: what changed, what was verified and how, what is left, decisions the user still needs to make.

## Improvement loop (mandatory — see /skill-maintenance)
Fix wrong statements above; add dated **Learnings** (what made a chantier slower/riskier than expected, useful test patterns); prune stale ones.

## Learnings
- 2026-10-03 (`AiSettings`, a record that had outgrown itself): the cheap trick that makes a wide record stop
  hurting is **`with*` methods plus a `defaults()`**, added in the same chantier as the grouping. Grouping alone
  does not help the tests - they still name every group; what helps is letting a test say only what it cares
  about. The three-step shape worked well and is worth copying for any record or interface widening: introduce
  the new shape with the old accessors delegating (verify), migrate the call sites (verify), delete the
  delegates (verify). For the migration itself, **split constructor arguments by balancing brackets and quotes
  rather than with a regex** - several arguments were themselves multi-line constructor calls, and a regex over
  that is how a refactor quietly corrupts a test. Evidence that nothing changed: the test count was identical on
  both sides.
- 2026-09-19: Initial version. Existing tests to copy patterns from: `AudioServiceImplTest` (Mockito on JDA `Guild`), `PluginConfigurationTest` (temp dirs), `FileDataStorageColdStartTest`.

## Known issues / open questions
- `PluginManagerTest` covers the plugin lifecycle end to end with real fixture jars (`core/testing/PluginJars`); extend it rather than building a new fixture.
