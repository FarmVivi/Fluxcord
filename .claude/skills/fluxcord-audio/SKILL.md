---
name: fluxcord-audio
description: Expert on Fluxcord voice/audio - AudioService/AudioServiceImpl, per-guild AudioPipeline (multi-plugin send mixing, priority/bypass/fade via PriorityManager and AudioMixer, receive fan-out), JDA voice + DAVE E2EE through JDAVE natives, and how the music plugin (lavaplayer) plugs in. Use when touching voice connections, send/receive handlers, volume/priority, Opus vs PCM, DAVE/native errors, or the music plugin's player.
paths:
  - fluxcord-core/src/main/java/fr/farmvivi/fluxcord/core/audio/**
  - fluxcord-api/src/main/java/fr/farmvivi/fluxcord/api/audio/**
  - plugins/music-plugin/**
  - examples/plugins/plugin-example-audio/**
---

# Audio

## Contract (`api/audio/AudioService`)
`registerSendHandler(guild, plugin, AudioSendHandler, initialVolume 0-100?, priority 0-100)`, `deregisterSendHandler`, `setVolume`, `registerReceiveHandler(guild, plugin, AudioReceiveHandler)`, `deregisterReceiveHandler`, `setPriorityThreshold(guild, int)`, `hasActiveSendHandler`, `hasActiveReceiveHandler`, `closeAudioConnection(guild)`, `closeAllConnectionsForPlugin(plugin)`. Constants `MIN/MAX_VOLUME`, `MIN/MAX_PRIORITY`, `DEFAULT_PRIORITY_THRESHOLD` live on the interface — read them, don't hardcode. Events in `api/audio/events` (`AudioSendHandlerRegistered/Removed`, `AudioReceiveHandlerRegistered/Removed`, `AudioVolumeChanged`, `AudioFrameMixed`).

## Core (`core/audio`)
- `AudioServiceImpl` — `pipelines: guildId → AudioPipeline`, `pluginGuilds: plugin id → guildIds` (keyed by id since 2026-09-20, P2). Creates the pipeline lazily, sets it as the guild's `AudioManager` send/receive handler, closes the voice connection when the pipeline becomes empty.
- `AudioPipeline` (~600 lines) — implements both JDA `AudioSendHandler` and `AudioReceiveHandler` for one guild. Every 20 ms JDA calls `canProvide()` then `provide20MsAudio()`. Strategy computed once per frame under `strategyLock`: if exactly one active source, **bypass** (its frames passed through, Opus allowed → `isOpus()` true); if several, all must be PCM and are mixed by `AudioMixer` with per-source volume × fade multiplier. Sources with `priority >= priorityThreshold` trigger fade-out of the others (`PriorityManager`, `FADE_STEPS`). Receive side fans `handleCombinedAudio` / `handleUserAudio` / `handleEncodedAudio` out to registered receive handlers.
- `AudioMixer` — sums 16-bit PCM stereo frames with clipping; `PriorityManager` — linear fade in/out multipliers per source name.
- Byte order: PCM is **little-endian** inside the core and big-endian at the JDA boundary. `AudioMixer.mix()` outputs big-endian directly; a bypassed PCM source is swapped by `ensureBigEndianFrame(le, gain)`, which also applies volume and fade. Opus is relayed untouched, so `setVolume` does nothing to it. One PCM and one Opus source active: the PCM one plays, the Opus frame is dropped.
- `SendStrategy.decide(states, threshold)` is the pure per-frame decision; `AudioPipeline` keeps fades, buffers and the JDA glue. `audio.fade-duration-ms` and `audio.ducking-level` set the fade. `AudioFrameMixedEvent` is only built when somebody listens.
- `pluginGuilds` is what `closeAllConnectionsForPlugin` walks: a guild leaves it only when the plugin has no handler of either kind left there (`untrackIfIdle`).
- Comments in this package are mostly French.

## Voice connection & DAVE
- JDA voice requires a DAVE implementation (mandatory since 2026-03-01). `core/discord/JDADiscordAPI.configureDaveSession()` sets `JDaveSessionFactory` from `club.minnced:jdave-*` (FFM, Java 25). Natives: `jdave-native-linux-x86-64`, `-linux-aarch64`, `-win-x86-64` in `fluxcord-core/pom.xml`; require glibc ≥ 2.38 → Ubuntu-based Docker images, not Alpine. `Enable-Native-Access: ALL-UNNAMED` is set in the jar manifest (shade + jar plugin).
- `RtpPaddingDaveSession` wraps every JDAVE session: JDA (6.8.0 and earlier) leaves the RTP padding on received frames, libdave then answers `Decrypt failed with error code FAILURE` and 8 to 10 % of the voice is lost. Temporary: `JdaRtpPaddingBugTest` fails on the first JDA version that fixes it (discord-jda/JDA#3182) and says what to delete.
- libdave returns the same `FAILURE` for "frame not encrypted" and "decryption failed"; its own log line (logger `LibDave`, DEBUG) tells which. A library reporting no failure proves nothing: in passthrough mode (first 10 s with JDAVE, always with KyokoBot's JDA adapter) encrypted frames come out as success and only Opus rejects them, so also count `OPUS_` errors (logger `AudioConnection`, DEBUG).
- Before changing JDA or JDAVE, measure real voice with `tools/voice-bench` (README there).
- Failure symptom: `UnsatisfiedLinkError` / warning from `configureDaveSession` at boot; voice then fails to connect. Running on macOS: no native shipped → voice won't work locally.
- Joining a channel is done by the plugin (`guild.getAudioManager().openAudioConnection(channel)`); the core only owns the send/receive handler object.

## Music plugin (`plugins/music-plugin`)
`MusicPlugin` (permissions in `onPreEnable`, commands + JDA listeners in `onEnable`) → `MusicManager` (per-guild `MusicPlayer`) → `player/MusicPlayer` + `TrackScheduler` (lavaplayer `AudioPlayer`, queue, repeat) → `audio/AudioPlayerManager` (lavaplayer sources; youtube via `dev.lavalink.youtube`), `ui/MusicPlayerMessage` + `ButtonHandler` (component interactions). Lavaplayer is shaded and relocated (see the plugin pom) because the plugin classloader is child-first and lavaplayer isn't in `CORE_PACKAGES`. Its `AudioSendHandler` is registered on the core service with a priority so an announcement plugin can duck it.
- Default volume is 100 on purpose: lavaplayer then passes Opus through untouched, any other value forces decode, scale and re-encode. `MusicPlayer.setVolume` acts on lavaplayer only, never on `AudioService.setVolume`.
- Every command extends `commands/MusicCommand` and is registered with `MusicPlugin.musicCommand(...)`; `MusicManager.preparePlayback(ctx)` resolves the player and joins the channel for `/play` and `/playlist load`.
- Autocomplete providers use `MusicManager.findPlayer(guildId)`, which never creates a player. When adding a suggestion, assert that the parser accepts it (`MusicAutocompleteTest`).
- `/playlist` stores track *metadata*, not encoded tracks, under `playlists.<lowercased name>` in the user or guild scope; saving or deleting a server playlist needs `music-plugin.admin`. `music.playlist_added` is something else: a lavaplayer playlist URL loaded by `/play`.
- Shutdown order: `musicManager.shutdown()` before `scheduler.shutdown()`.

## Testing
- Existing: `AudioMixerTest`, `PriorityManagerTest`, `AudioServiceImplTest`, `AudioPipelineTest` (13; mocks `Guild`/`AudioManager`, scripted `AudioSendHandler`s, reads the first big-endian sample of each frame to check levels). Covers bypass vs mix, Opus relay, PCM-over-Opus, high-priority Opus choice, fade-out/threshold, deregister, close.
- Real voice can only be checked with a smoke run + joining a channel (`/verify --smoke`, then a music `play` command).
- Music plugin: `MusicCommandTestBase` is the mould for command tests. Never drive a real lavaplayer `AudioPlayer` with `TestAudioSource` tracks (each ends at once and the queue drains by itself, green locally and red on CI): use `testing/ScriptedAudioPlayer.create()`. State persistence needs `TestAudioSource` tracks, since a Mockito `AudioTrack` cannot be encoded. `MusicManager(plugin, AudioPlayerManager)` is the seam that avoids building every provider client.

## Improvement loop (mandatory — see /skill-maintenance)
Verify what you used against the code, fix or delete wrong lines, add dated **Learnings**, prune resolved **Known issues**. Keep < 300 lines.

## Learnings
- 2026-12-27: `util/TrackText` writes every track shown in an embed (title and address bounded, lines grouped into fields).
  Never format `[title](uri)` by hand: ten long titles made `/queue` fail in production.
- 2026-12-20 (production): 7 `MISSING_KEY_RATCHET` in 0.1 s, 1.5 s after joining (the speaker's key has not arrived yet),
  then 174 `FAILURE` in 4 h 15, that is 3.5 s of voice. Only a word said right after the bot joins can be lost. The key
  exchange belongs to JDAVE; nothing on our side to fix.
- 2026-12-20: **The voice connection is shared; a plugin only lets go of its own handler.** The music plugin closed it
  itself five minutes after the last track, hanging up on whoever was talking to the voice agent.
  `AudioService.closeAudioConnection(guild)` is for leaving on purpose (the `/leave` command): it fires
  `AudioConnectionClosingEvent` first, so that each plugin puts its things away, then closes.
- 2026-10-04 (YouTube): playback failing with `Must find sig function from script` is **not** a stale
  dependency. lavaplayer 2.2.7 is current and the pinned `youtube-source` snapshot is the tip of master
  (no 1.18.3 exists). Replay the plugin's own player request before believing the error: ours answered
  HTTP 200, `playabilityStatus: LOGIN_REQUIRED`, zero formats - the first client is refused, every client
  is tried, the last needs a signature, and the cipher is only where the chain ends. Cure: an identity
  (`providers.youtube.oauth.refresh_token`, or `po_token` + `visitor_data`). **Only the `TV` client supports
  OAuth** - the library warns "OAuth has been enabled without registering any OAuth-compatible clients" and
  without it the token is obtained and used by nobody. With an identity, ~90 % plays and the stream comes
  from `IOS`, which needs no signature at all.
- 2026-10-04 (transient failures): about **one stream request in ten** still dies on the cipher, and the
  same track plays on the next attempt - it is not a property of the track. `onTrackException` retries once
  and then gives up. Two traps when touching that: a clone starts at position zero (carry the position
  over), and clearing the retry budget in `onTrackStart` for the same track is an endless loop, because the
  retry itself starts the track. Restarts are where this hurt most: resuming re-resolves the stream of
  whatever was playing, so "the bot skips the music when it reconnects" is this, not the restore.
- 2026-10-04 (`MusicPlayerMessage` rate limits): editing the player message more often than about once every
  five to six seconds earns a steady stream of 429s on `PATCH /channels/{id}/messages/{id}`. Worse, the
  failure path used to call `createNewMessage`, so being throttled *created* traffic (a POST and a DELETE in
  place of an edit) and the backlog never drained. `MIN_EDIT_INTERVAL_MS` is 5 s; a failed edit reposts only
  on `UNKNOWN_MESSAGE`; the "am I still the last message" lookup runs only when something changed.
- 2026-10-04 (the player message goes dead): `renderNow` returns immediately when `messageChannel` is null,
  and that channel is only set by a command that *has* one. A command run by the AI or the console has none,
  so a session where nobody typed in a text channel saves no `textChannelId` and the message is never
  updated again after a restart. `SessionPersistence` now falls back to the conversation's own channel.
  If the player looks frozen, check the saved state for `textChannelId` before anything else.
- 2026-09-26 (ai-audio-plugin, receive side): **per-speaker reception works through the core pipeline** — `AudioPipeline.canReceiveUser()` is true as soon as one registered handler wants it, and `handleUserAudio` relays JDA's `UserAudio` untouched, so `userAudio.getUser()` is available to a plugin. That is the only way to attribute speech: `handleCombinedAudio` gives one mixed stream and `getUsers()`, never who said what. JDA delivers **big-endian** 48 kHz stereo (`AudioReceiveHandler.OUTPUT_FORMAT`), the opposite of the internal little-endian convention, so received audio has to be byte-swapped (`PcmAudio.fromBigEndian`).
- 2026-09-26: silence is **an absence of packets, not an event** — JDA only calls `handleUserAudio` while someone speaks. Anything that needs to know an utterance ended has to poll (`SpeechSegmenter.poll(now)` from a scheduler, 250 ms in the plugin). Keep the audio thread to appending bytes: it must return well inside 20 ms, so no HTTP call and no JDA REST from there.
- 2026-09-26: playing synthesised speech needs **one long-lived send handler per guild with a queue**, not one handler per utterance — `AudioServiceImpl` closes the voice connection when a guild's pipeline becomes empty, so deregistering after each sentence drops the connection between two answers. `PcmSendHandler` (queue + 3840-byte frames + silence padding) is the shared pattern; it reports PCM so the core applies the volume and ducks the music plugin (priority 80 by default, above the 70 threshold).
- 2026-09-26: `javax.sound` is not usable to reach Discord's format from a TTS answer — the default JDK providers do not convert mono to stereo, and a 24 kHz mono answer is the normal case (OpenAI, Kokoro; Piper gives 22.05 kHz). `PcmAudio.resample(rate, channels)` does it directly (linear interpolation, averaging for stereo→mono) and also produces the 16 kHz mono that transcription endpoints want — 6× less data than sending 48 kHz stereo.
- 2026-09-26: **`PcmAudio` and `PcmSendHandler` live in `fluxcord-api`** (`fr.farmvivi.fluxcord.api.audio`), not in a plugin: any plugin sending or receiving audio needs the same three conversions (RIFF/WAVE in and out, linear resampling to 48 kHz stereo, the big-endian flip at the JDA boundary). The audio example's receive handler now calls `PcmAudio.fromBigEndian` instead of swapping bytes itself. Its `WavFileSendHandler` is kept on purpose: it streams a file frame by frame, while `PcmSendHandler` queues clips already in memory — different jobs. This also gave the api its **first tests** (it had none, and no test dependencies).
- 2026-09-26 (music permissions): one node per **action**, never per input method — `play` (play/pause/stop/seek), `skip`, `queue` (queue/nowplaying/loop/shuffle/remove), `volume`, `admin` (clear), `playlist`. Commands declare it with `.permission(permissionKey(node))` and `ButtonHandler.hasPermission` checks the same node from its legacy `music.<node>` literal (it rebuilds the prefix from the plugin id). Before this, only the buttons checked anything, so an OP-only volume was bypassable by typing `/volume`. The table is pinned by `MusicPluginTest.everyCommandDeclaresThePermissionItsButtonChecks` and documented in the plugin README — change all three together.
- 2026-09-26: the progress bar lives once, in `music/util/ProgressBar`. Never inline the arithmetic again: a live stream has no usable duration (dividing by it throws inside the refresh loop) and `position == duration` puts the knob one past the last character.
- 2026-09-26 (testing `MusicManager.loadTrack`): the load outcomes are reachable by capturing the `AudioLoadResultHandler` the manager hands to `loadItemOrdered`, then calling `trackLoaded` / `playlistLoaded` / `noMatches` / `loadFailed` on it. Beware the existing seam: `sourceRegistry()` returns a **spy** of the real LavaPlayer manager, so `loadItemOrdered` really runs, goes looking for the query, fails and calls the handler back asynchronously — on top of whatever the test drives, which shows up as extra queue entries and flakiness. Stub it (`doAnswer(inv -> null)`) in the tests that drive the handler only: the `/playlist load` test depends on the real one.
- 2026-09-26: `MusicManager.playlistLoaded` identified the first track with `tracks.indexOf(track)` inside the loop — quadratic, and by equality rather than position, so a playlist holding the same track twice would have jumped the queue again halfway through. Indexed loop now.

## Known issues / open questions
- `MusicPlayerMessage` (embeds and `RestAction` chains) has no unit test; a smoke run is the check.
