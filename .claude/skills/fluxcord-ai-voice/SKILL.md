---
name: fluxcord-ai-voice
description: Reference for the voice agent (plugins/ai-audio-plugin) - what the maintainer wants it to be (needs and decisions already taken, do not ask again), how a sentence travels from Discord to the model and back, everything the model is told (system prompt, context, tools, memory), the Gemini Live protocol rules, and how to test it for real. Use before touching /converse, wake word, who the bot answers, hanging up, prompts, tools given to the model, memory, transcription, realtime models or their price.
paths:
  - plugins/ai-audio-plugin/**
---

# Voice agent

**If `suivi.md` exists next to this file, read it first: what is done and what is left, in the maintainer's language.
It is local and must never be committed. Update it in the same turn as the work or the decision.**

What was measured about the providers (Ollama, OpenAI, Google, Kokoro, SearxNG) and the flags they silently ignore is in
[mesures.md](mesures.md): read it before changing a model, a provider or a request flag.

## 1. What it is for (validated by the maintainer, 2026-12-20)

A **cheap** conversational agent in a Discord voice channel. Check every change against this list.

1. It listens to everything **locally and for free**.
2. It answers **only what is asked of it**, and stays quiet while people talk to each other.
3. It knows **who** is speaking, what that person asks, and acts with **that person's** rights.
4. It acts with its tools (bot commands, web search) and **carries the request through** before speaking.
5. Only sentences meant for it reach the paid service.
6. It **hangs up by itself**: fast when the room moves on, patiently in silence, at once on a goodbye.
7. **Everything is generic.** No bot name, server, command or plugin is named in code or prompts. Names come
   from Discord or the configuration; commands are dynamic and describe themselves.

## 2. Decisions (do not ask again; change only with the maintainer)

| Topic | Decision | Date |
| --- | --- | --- |
| Answer length | Depends on the request, **never capped**: "name ten tracks" gets ten. One or two sentences everywhere was judged too curt. Do not over-constrain the model | 2026-12-20 |
| Follow-up without the name | 8 s for the person just answered, if nobody else spoke; after that the local judge decides | 2026-12-20 |
| Room talking to itself | Never extends the session; a sentence not for the bot ends it from 8 s after the last exchange | 2026-12-20 |
| Goodbye | The model hangs up on a goodbye only, never because it is done | 2026-12-20 |
| Overheard sentences | Up to 12, as **text**, sent with the next sentence meant for the bot. Never their audio | 2026-12-20 |
| Names that wake it | The name shown in the server. The persona name only when it is part of it, or alone; elsewhere, bot by bot, through `conversation.wake_word` (a list, or a single value) | 2026-12-27 |
| The name and nothing else | Opens the session, says nothing | 2026-11-07 |
| No narration | It does not announce an action, then report it | 2026-10-04 |
| Rights | A command runs as whoever asked, never as the bot | 2026-10-03 |
| Model | `gemini-live-1`; fallback `gemini-4-live`. No Qwen (data in Asia), no Meta | 2026-12-19 |
| Ambiguous request | Look for the answer in what was said and in the state first; ask in a few words only if nothing settles it | 2026-12-20 |
| How a command works | `CommandBuilder.details(...)`, written and translated in the command's own plugin, also shown by `/help` | 2026-12-20 |
| Leaving the channel | `/leave`, a core command open to anybody in the bot's channel. A goodbye only hangs up | 2026-12-20 |
| Current state | Each plugin may give **one short line** (`PluginCommandAdapter.describeState`), sent with every request. Watch its size | 2026-12-20 |
| Personality | Adapts to the channel, the people and what it remembers: dry wit and comebacks with people who tease, never real insults; not the same voice everywhere. Greets by name on `/converse start`, not after a restart | 2026-12-20 |
| Memory | Two levels, see section 5 | 2026-12-20 |
| Cost | Trade old audio for text, no transcription by the service, metrics per server and channel, per person in logs only | 2026-12-20 |
| Memory across servers | A person's tastes follow them. What concerns a server or channel stays there | 2026-12-20 |
| Memory source | Only what was said **to** the bot and its answers, not what people say to each other | 2026-12-20 |

## 3. A sentence, from Discord to the answer

`TranscriptionSession` (per speaker) -> `SpeechSegmenter` (1.2 s of silence ends it) -> `SpeechRecognitionService`
(loudness floor, local transcription, echoes of the name list dropped) -> `ConversationService.onTranscription`:

- no session: `Address` looks for the name -> `WakeGate.engage` opens one and hands over the recording;
- session open: `RealtimeConversation.offer` -> `aimOf`: name, or follow-up, or `ModelAddressedToUs` (local model).

For the bot: one message to the service with what was overheard, who is speaking, and the recording. Somebody
else than the person being answered **waits their turn**: any message cuts off the answer in progress.

`RealtimeService.judgesLocally()` selects this path (Gemini, `wake_locally`, not `service_turns`). Otherwise the
packets are streamed (`hear`), as with OpenAI, which gives the words before it answers.

## 4. What the model is told

- **System prompt** (`ConversationPrompt`): who it is, how it speaks, how it acts, who it listens to, when it
  leaves. One rule per need, said once. Look for an existing rule before adding one, and measure with and without.
- **Context** (user message, never system): server, channel, its name there, who is present. All of it is
  written by strangers, hence never in the system prompt.
- **With each sentence**: what was overheard, then `Now "X" says this to you:`, then the recording.
- **With each sentence**, before it: the one-line state of each plugin, so "take that off" has a "that".
- **When it arrives** (`/converse start` only): a request to greet that person by name, with the time of day.
- **Tools**: bot commands (`CommandTools`, catalogue built at run time), web search, memory, hang up. A tool
  result must say what really happened: the model repeats it. Advice about one command belongs to that
  command's own description in its plugin, never in this one.

### What the published guides say, and what we take from it

Read on 2026-12-20: Anthropic (*Building effective agents*, *Writing tools for agents*, *Effective context
engineering*), Google (*Live API best practices*, *Function calling*), OpenAI (*Practical guide to building agents*).

- **Describe a tool as to a new colleague**: what it does, when to use it, its limits, its neighbours. If a human
  could not tell which of two to use, the model cannot either. -> `details`.
- **Closed lists instead of free text, and validate before running.** -> choices are listed; a wrong value is
  refused with the right ones.
- **Ground truth at each step**: what tools answer and the real state, not what the model believes. -> results are
  waited for, state is given.
- **The smallest set of useful words.** Attention is limited, and Google bills **the whole session again at every
  turn**. -> short state, short prompt, hang up soon. Never answer a failure by stacking one more rule.
- **Notes kept outside the context** are the recommended long-term memory, and older things are fetched on
  demand. -> section 5.
- **Start simple, add only what a measurement justifies, and keep a set of realistic scenarios.** -> section 7.
- Not followed: one function per command (Google advises at most 10 to 20 tools, we have more commands than
  that). Worth trying if wrong arguments come back.

## 5. Memory

| Level | What | Where | Given |
| --- | --- | --- | --- |
| Short term | what was said in the channel in the last 10 minutes, at most 20 turns, with ages | `ConversationMemory.recentHistory` | when a session opens |
| Long term | short sentences: a person's tastes (every server), other facts about them (this server), the server, the channel | `Notes` | in the context, for the people present |
| Raw sentences | 40 per channel, 200 per server, 100 per person | `ConversationMemory` | on demand, `MemoryTools`, this server only |

- **Who writes the notes**: `AfterConversation` collects what is said to the bot and its answers, waits for 45 s of
  quiet (the same local model transcribes), then `NoteTaker` asks three small questions: write, check the old ones,
  sort the new ones by topic. The code keeps allowed topics only, so anything private or unclassified is dropped.
- **On request**: `NoteTools` (`remember_this`, `forget_this`). One may note about oneself, the server or the
  channel, never in somebody else's notes. `/forget` erases notes, and drops what is still waiting to be read.
- Everything about a person is stored under that person, so forgetting them works across servers.
- The mood of a realtime session is read at the same moment.

## 6. Gemini Live rules

- Wait for `setupComplete` before sending anything else.
- **The words of a turn arrive only once the turn is closed**, and closing it asks for the answer. Waiting for
  them to decide makes the bot deaf.
- `clientContent` (ordered, explicit end) and `realtimeInput` must not be mixed: no ordering guarantee, and a
  turn was lost that way. A recording goes in `clientContent` as `inlineData`; not documented, measured at
  0.3 to 0.6 s whatever its length.
- Every `clientContent` interrupts the answer in progress.
- Functions must be declared `BLOCKING`, which excludes `thinkingLevel` above minimal.
- `gemini-live-1` refuses `role: "model"` turns and `history_config` here.
- Limits: 15 min of audio, 120 s without any message.
- Price: $3 / $12 per million audio tokens, 25 tokens per second. Text $0.75 / $4.50. Silence is free. The whole
  session is billed again at every answer, twice when a tool is used. Measured: 0.4 cent for one command in a fresh
  session, 0.6 to 1.3 cents per exchange in a conversation. Instructions and tools: about 2,100 tokens.

### What an answer costs, and what is done about it

Measured on 30 answers, 2026-12-20: about 0.5 cent each. Instructions and tools 0.13, voice heard 0 to 0.2 (it grows), the
service's hidden thinking 0.1 to 0.27, voice spoken 0.13.

- **Old audio is traded for text**: past `compact_after_audio_tokens` (1,000), `RealtimeConversation.compactIfWorthIt`
  reopens the session in a silence and gives it the transcript. Seen for real: 406 tokens of audio became 66, and it
  still knew what had been said.
- **Input transcription is off** when the local transcriber listens (`heardLocally`).
- **Thinking cannot be switched off**: 224 to 608 tokens per answer, billed as text, at the lowest level (`MINIMAL`).
- **The cache rarely helps us**: Google says it needs 4,096 tokens and always recomputes the last 2,050. In production
  (2026-12-20) most answers had 0 cached token, a few had 3,055. Computed from those bills, not measured: a sure cache hit
  saves about 0.22 cent, as much as carrying 730 fewer tokens of audio. So reopening at 1,000 still wins, and a higher
  threshold costs more.
- **A bill adds up every round of tools**: 7,480 tokens of audio for ten rounds is a session holding about 750. The
  threshold is compared with the bill, so an answer with many tools reopens the session early. Harmless for the price.
- Paid tests: estimate the cost of the whole series first. Up to 10 cents, run it and say what it cost; above, or if it cannot be estimated, ask the maintainer first. Prefer free local tests.
- Figures: `VoiceMetrics`, totals per server and channel in `/metrics`, the person in the log line only.

## 7. Testing: unit tests are not enough

Every serious failure so far passed the unit tests. Before handing the bot over, hold **several turns** with
the real service through the real classes: a follow-up without the name, two people, a long sentence, a
request of several steps, people talking to each other, a goodbye. Build clips with the local synthesis, use
fake tools that answer **exactly** like the real ones (a vague answer changes what the model does), and repeat
each scenario at least three times. Then a live test with the maintainer, reading the log.

## Improvement loop (mandatory, see /skill-maintenance)

Fix what the code contradicts, add dated learnings, prune. Record every new decision in section 2 **in the same
turn it is taken**.

## Learnings

- 2026-12-20: The local transcriber is a chat model and **obeys what it hears**: it answered "tell me ten songs"
  with ten songs, and noise with the bot's names (12 clips of 12). A system message saying nobody is talking to
  it fixed both: wrong words 29 % -> 8 %, names on noise 12 -> 0. Wording matters, measure any change to it.
- 2026-12-20: It can also recite its own instruction, names included. Such an answer counts as nothing heard.
- 2026-12-20: A dedicated transcription model (Cohere) was perfect on noise but takes no list of names, so it
  never wrote the bot's.
- 2026-12-20: The local judge never took a human conversation for a request (16 of 16) and misses about one
  real request in three. Telling it what the bot can do changed nothing.
- 2026-12-20: Asked for the separate tracks of a soundtrack: 0 of 3 carried through before, 4 of 4 once the tool
  said "one call does one thing, find out which ones first", and the command's result was waited for.
- 2026-12-20: "Take that song off" emptied the queue and left the song playing, 4 times of 4. With `details` and the
  state line: right 4 times of 4, at the same speed. Background reasoning (`thinkingLevel: LOW`) also fixed it but
  answers 2 to 3 s later and fills with "hmm, one moment".
- 2026-12-20: Asked to repeat "all of it", the model made up the value `all`, because the choices of an option were
  never shown to it, and the command took it for the current track.
- 2026-12-20: **Give the small local model one small question at a time.** Asked for the updated list of notes in one
  go, with a ban on private topics, it noted an illness and a vote every time and lost valid notes. Asked to write
  freely, then to give each sentence a topic, it let nothing private through. It also stops at the number of items
  the example shows: give it the exact shape, with every number.
- 2026-12-20: Character rules work without examples: insulted, it answers with one dry line (9 of 9); told of a lost
  pet, it drops the jokes (8 of 8 answers). First words of a greeting: 0.6 s.
- 2026-12-20: The same command is sometimes sent several times when its result is vague. With the real wording
  it was not.

- 2026-12-20 (production): **"the bot no longer answers" can be a session that ended.** It hung up 16 s after the last
  exchange because people were talking, and the next fifteen sentences needed the name again. Read, at `INFO`,
  `Disengaged`, then `Sentence not for the bot` and its `reason` (`NotForUs`): `name_not_heard`, `name_almost_heard`
  (misspelt by the transcriber), `persona_name_does_not_wake`, `judged_not_for_the_bot` (session open). Never the words.
- 2026-12-27: a bot people call by its persona name gets it through `conversation.wake_word`, on **one** bot per server.
- 2026-12-27: `CommandTools` takes a list of arguments, one run each (25 at most), instead of one call per track. The
  wording given to the model changed and was **not measured** with the real service.
- 2026-12-27: whatever a command answers is written to the asker, so its "you" is that person. `report` says so, and
  words a missing permission itself (`CommandResult.getMissingPermission`).

## Known issues / open questions

- The `${VARIABLE:default}` values of the plugin's `config.yml` are read as they are: nothing replaces them, and plugin
  configurations do not read `FLUXCORD_*` either (only the core's does). Write real values in the file.

- The local transcription is still the weak link: a synthetic French "Chris" is recognised 4 times out of 8.
- `remember_this` / `forget_this` are called about one time in two: the model answers "noted" and calls nothing. The
  notes taken after the conversation catch it. The wording of the tools was improved since and not measured again.
- What is said in the last 45 s before a shutdown is not noted.
- The greeting exists only with a realtime service.
- With Gemini and `wake_locally: false`, the bot cannot tell whether it is spoken to; a warning is logged.
- `conversation.max_reply_tokens` (220) still caps answers on the turn-based path, against the decision on length.
