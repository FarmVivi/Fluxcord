package fr.farmvivi.fluxcord.plugins.aiaudio.realtime;

import fr.farmvivi.fluxcord.api.message.MessageStyle;
import fr.farmvivi.fluxcord.plugins.aiaudio.AIAudioPlugin;
import fr.farmvivi.fluxcord.plugins.aiaudio.AiSettings;
import fr.farmvivi.fluxcord.plugins.aiaudio.SpeechRecognitionService;
import fr.farmvivi.fluxcord.plugins.aiaudio.conversation.ConversationPrompt;
import fr.farmvivi.fluxcord.plugins.aiaudio.conversation.ToolSource;
import fr.farmvivi.fluxcord.plugins.aiaudio.conversation.WakeGate;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.ConversationContext;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.ConversationMemory;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.PersonaSnapshot;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import org.slf4j.Logger;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Holds one full-duplex conversation per guild, and wires it to the audio pipeline.
 *
 * <p>Thin on purpose: opening a socket, registering a receive handler, and taking them both away again. The
 * decisions are in {@link RealtimeConversation} where they can be tested, and the frames in
 * {@link RealtimeProtocol}.
 *
 * <p>The persona, the memory and the tools are the same objects the turn-based path uses. That was the point of
 * building this second: nothing about who the bot is or what it remembers depends on which way the conversation
 * is held.
 */
public class RealtimeService {

    private final AIAudioPlugin plugin;
    private final ConversationMemory memory;
    private final java.util.List<ToolSource> toolSources;
    private final Logger logger;
    private final LongSupplier clock;
    private final Map<String, RealtimeConversation> conversations = new ConcurrentHashMap<>();
    /**
     * Where each guild's failures are reported, and the text channel a command run by the model keeps.
     *
     * <p>Kept here rather than only captured in a lambda because somebody else needs to read it: a tool that
     * runs a Discord command has to be given a channel, and when this path is the one answering, this is
     * where the only channel there is lives. Without it the model ran {@code play} with no channel at all.
     */
    private final Map<String, MessageChannel> outputs = new ConcurrentHashMap<>();
    /**
     * Closes turns that silence has ended.
     *
     * <p>One scheduler for every guild, as in the transcription service: silence is an absence of packets
     * and never an event, so somebody has to look.
     */
    private final java.util.concurrent.ScheduledExecutorService ticker =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "ai-audio-realtime-turns");
                thread.setDaemon(true);
                return thread;
            });
    /**
     * The one thread that owns every conversation's turn-taking state.
     *
     * <p>Three threads used to mutate it at once - the audio thread, the ticker and the websocket - with no
     * lock between them. They all post their work here instead. One thread for every guild is enough: the
     * work is reading a frame and writing to a socket, and anything that waits on a network goes to
     * {@link #workers}.
     */
    private final java.util.concurrent.Executor inbox;
    /** Where the tools run, so a web search never holds back the audio queued behind it. */
    private final java.util.concurrent.Executor workers;
    /** Only the executors this service created itself, so {@link #shutdown()} closes no borrowed one. */
    private final java.util.List<java.util.concurrent.ExecutorService> owned;
    /**
     * Who decides the grey-zone sentences - the ones with no name in them, arriving after the follow-up
     * window, in a session that is still open. Injected so a test is never one network call away from a
     * verdict it did not ask for.
     */
    private final fr.farmvivi.fluxcord.plugins.aiaudio.conversation.AddressedToUs addressedToUs;
    private final java.util.function.BiFunction<AiSettings.RealtimeSettings,
            java.util.function.Consumer<RealtimeProtocol.Event>, RealtimeLink> links;

    public RealtimeService(AIAudioPlugin plugin, ConversationMemory memory,
                           java.util.List<ToolSource> toolSources) {
        this(plugin, memory, toolSources, System::currentTimeMillis);
    }

    RealtimeService(AIAudioPlugin plugin, ConversationMemory memory, java.util.List<ToolSource> toolSources,
                    LongSupplier clock) {
        this(plugin, memory, toolSources, clock,
                (settings, sink) -> RealtimeSession.open(plugin.getHttp(), dialect(settings),
                        settings.url(), settings.apiKey(), sink),
                thread("ai-audio-realtime-inbox"), tools());
    }

    private RealtimeService(AIAudioPlugin plugin, ConversationMemory memory,
                            java.util.List<ToolSource> toolSources, LongSupplier clock,
                            java.util.function.BiFunction<AiSettings.RealtimeSettings,
                                    java.util.function.Consumer<RealtimeProtocol.Event>, RealtimeLink> links,
                            java.util.concurrent.ExecutorService inbox,
                            java.util.concurrent.ExecutorService workers) {
        this(plugin, memory, toolSources, clock, links, inbox, workers,
                java.util.List.of(inbox, workers),
                // The free local model, on the pool that already takes anything waiting on a network. Asked
                // about sentences the bot might otherwise answer, which in a busy channel is most of them -
                // paying a hosted model to decide whether to pay a hosted model is the wrong shape.
                new fr.farmvivi.fluxcord.plugins.aiaudio.conversation.ModelAddressedToUs(
                        plugin.getLogger(),
                        new fr.farmvivi.fluxcord.plugins.aiaudio.ai.OpenAiChatModel(
                                plugin.getSettings().chat().endpoint(), plugin.getHttp(),
                                plugin.getSettings().chat().temperature(),
                                plugin.getSettings().chat().reasoningEffort()),
                        workers));
    }

    private static java.util.concurrent.ExecutorService thread(String name) {
        return java.util.concurrent.Executors.newSingleThreadExecutor(daemon(name));
    }

    private static java.util.concurrent.ExecutorService tools() {
        return java.util.concurrent.Executors.newCachedThreadPool(daemon("ai-audio-realtime-tools"));
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    /**
     * @param links how to open the connection, given the settings and where events should go; injected so a
     *              test can drive the wiring - registering the handler, reporting a failure, releasing it all
     *              again - without a socket, which is the only part of this that cannot be exercised
     */
    RealtimeService(AIAudioPlugin plugin, ConversationMemory memory, java.util.List<ToolSource> toolSources,
                    LongSupplier clock,
                    java.util.function.BiFunction<AiSettings.RealtimeSettings,
                            java.util.function.Consumer<RealtimeProtocol.Event>, RealtimeLink> links) {
        // Inline: a test drives the threads itself, and asserting on what a background thread sent is how a
        // suite starts sleeping for a tenth of a second to see if something happened yet.
        this(plugin, memory, toolSources, clock, links, Runnable::run, Runnable::run, java.util.List.of(),
                fr.farmvivi.fluxcord.plugins.aiaudio.conversation.AddressedToUs.never());
    }

    private RealtimeService(AIAudioPlugin plugin, ConversationMemory memory,
                            java.util.List<ToolSource> toolSources, LongSupplier clock,
                            java.util.function.BiFunction<AiSettings.RealtimeSettings,
                                    java.util.function.Consumer<RealtimeProtocol.Event>, RealtimeLink> links,
                            java.util.concurrent.Executor inbox, java.util.concurrent.Executor workers,
                            java.util.List<java.util.concurrent.ExecutorService> owned,
                            fr.farmvivi.fluxcord.plugins.aiaudio.conversation.AddressedToUs addressedToUs) {
        this.addressedToUs = addressedToUs;
        this.inbox = inbox;
        this.workers = workers;
        this.owned = owned;
        this.plugin = plugin;
        this.memory = memory;
        this.toolSources = toolSources == null ? java.util.List.of() : java.util.List.copyOf(toolSources);
        this.logger = plugin.getLogger();
        this.clock = clock;
        this.links = links;
    }

    /**
     * The dialect the configured service speaks.
     *
     * <p>Chosen from the configuration rather than guessed from the URL: a self-hosted proxy in front of
     * either service would make the URL say nothing about the protocol behind it.
     *
     * @param settings the realtime settings
     * @return the protocol to talk
     */
    static RealtimeProtocol dialect(AiSettings.RealtimeSettings settings) {
        return switch (settings.api()) {
            case OPENAI -> new OpenAiRealtime();
            case GEMINI -> new GeminiRealtime(settings.model());
        };
    }

    /**
     * Opens a conversation in a guild, if one is not already open.
     *
     * @param guild  the guild; the bot must already be in a voice channel
     * @param output where to report a failure
     * @return false when one was already open, or when there is no voice channel
     * @throws RealtimeException if the connection could not be opened
     */
    public boolean start(Guild guild, MessageChannel output) {
        return start(guild, output, true);
    }

    /**
     * Opens a conversation, optionally without taking the receive handler.
     *
     * @param registerHandler false when somebody else owns the handler and will divert the audio here,
     *                        which is how the session is only opened once the bot has been addressed
     * @return false when one was already open, or when there is no voice channel
     */
    public boolean start(Guild guild, MessageChannel output, boolean registerHandler) {
        AudioChannel channel = guild.getAudioManager().getConnectedChannel();
        if (channel == null || conversations.containsKey(guild.getId())) {
            return false;
        }
        AiSettings settings = plugin.getSettings();
        AiSettings.RealtimeSettings realtime = settings.realtime();
        long now = clock.getAsLong();
        PersonaSnapshot snapshot = PersonaSnapshot.of(plugin.getPersonaStore(), memory,
                ConversationContext.of(channel, memory, settings.chat().historyTurns(), 0), now);

        java.util.List<String> names = plugin.botNames(guild);
        // The hang-up tool is offered here and not from the plugin's shared list, because it is the only
        // tool whose meaning depends on there being a session: the turn-based path has nothing to end. The
        // holder is what breaks the circle - the tool needs the conversation, the conversation needs the
        // tool - and it is written before anything can call it, on this thread, which is why a plain
        // reference is enough.
        java.util.concurrent.atomic.AtomicReference<RealtimeConversation> self =
                new java.util.concurrent.atomic.AtomicReference<>();
        java.util.List<ToolSource> sources = new java.util.ArrayList<>(toolSources);
        sources.add(new fr.farmvivi.fluxcord.plugins.aiaudio.conversation.HangUpTools(reason -> {
            RealtimeConversation open = self.get();
            if (open != null) {
                open.endAfterSpeaking(reason);
            }
        }));
        RealtimeConversation conversation = new RealtimeConversation(logger, dialect(realtime), clock,
                sources,
                audio -> plugin.getTextToSpeech().play(guild, audio),
                () -> plugin.getTextToSpeech().interrupt(guild),
                turn -> rememberAndWriteDown(guild, turn),
                message -> report(output, message),
                realtime.serviceDecidesTurns(), realtime.silence().toMillis(),
                // Who decides a sentence is for the bot depends on who opened this session, and asking
                // twice is what made it deaf. With wake_locally the gate opened it precisely because the
                // bot had just been named, and it closes again after a quiet window - so inside that window
                // every sentence is an answer owed, which is the difference between a bot you talk to and a
                // bot you summon anew for each question. Without it the session is simply open, nobody
                // having vouched for anything, and the name is the only thing separating a question from a
                // conversation between other people.
                // Not "always true": a turn opens on any packet at all, and JDA delivers packets for a
                // cough, a keyboard or a chair. Answering one of those makes the bot announce itself into
                // a room that said nothing - "yes, I'm here, how can I help?" - which is how a wake word
                // used to be the thing accidentally preventing it. What is required now is that something
                // was actually heard, not that the bot was named.
                // The name, in both cases. It used to be "anything at all" once the gate had opened a
                // session, which made the bot a participant in every conversation held in front of it. What
                // the name does not settle, the follow-up window and then the classifier do.
                spoken -> settings.chat().isAddressedToUs(spoken, names),
                inbox, workers, addressedToUs, realtime.followUp().toMillis())
                // The same floor the local transcriber uses, and on purpose: it is one fact about one
                // microphone - the level below which this room is not producing voice - so it is one knob,
                // calibrated from one log. What differs is what is done with it: there a whole utterance is
                // dropped, here a 20 ms packet is held back from a stream billed by the second, which is
                // why the gate holds and pre-rolls instead of comparing.
                .gatedBy(new fr.farmvivi.fluxcord.plugins.aiaudio.transcription.VoiceGate(
                        settings.transcription().minLoudnessDbfs()))
                // Without the handler, the wake gate owns this session and opens another on the bot's name.
                .endingWhenTheRoomMovesOn(registerHandler ? 0 : MOVED_ON_MS)
                .knowing(() -> states(guild))
                .measuredBy(meter(guild.getId()))
                .reporting(turn -> {
                    if (plugin.getAfterConversation() != null) {
                        plugin.getAfterConversation().said(turn);
                    }
                });
        if (!registerHandler && judgesLocally()) {
            conversation.heardLocally(realtime.compactAfterAudioTokens());
        }
        self.set(conversation);

        String instructions = ConversationPrompt.systemMessageFor(snapshot, now);
        // The bot's own names go in the vocabulary, because they are what wakes it: a name the transcriber
        // cannot spell is a bot that never answers.
        java.util.List<String> vocabulary = new java.util.ArrayList<>(settings.transcription().vocabulary());
        names.stream().filter(name -> !vocabulary.contains(name)).forEach(vocabulary::add);
        conversation.start(snapshot, instructions, realtime.voice(), botUserId(),
                sink -> links.apply(realtime, sink), java.util.List.copyOf(vocabulary));

        conversations.put(guild.getId(), conversation);
        openedAt.put(guild.getId(), now);
        if (plugin.getVoiceMetrics() != null) {
            plugin.getVoiceMetrics().sessionOpened(guild.getId(), channel.getId());
        }
        if (output != null) {
            outputs.put(guild.getId(), output);
        }
        if (registerHandler) {
            handlers.add(guild.getId());
        }
        if (!realtime.serviceDecidesTurns()) {
            // Kept, so that stop() can cancel it. It was scheduled and forgotten, and nothing noticed
            // while a session lasted a whole conversation: tick(guildId) looks the conversation up by id,
            // so a ticker left over from a closed session simply found nothing and returned. Then the model
            // was given a way to hang up, sessions started opening and closing several times a minute, and
            // every one of them left another 250 ms timer behind driving the CURRENT conversation. MEASURED
            // 2026-11-07: seven sessions in one run, so seven tickers.
            java.util.concurrent.ScheduledFuture<?> previous = tickers.put(guild.getId(),
                    ticker.scheduleWithFixedDelay(() -> tick(guild.getId()), TICK_MS, TICK_MS,
                            java.util.concurrent.TimeUnit.MILLISECONDS));
            if (previous != null) {
                previous.cancel(false);
            }
        }
        if (registerHandler) {
            if (!realtime.serviceDecidesTurns() && dialect(realtime).answersOnTurnEnd()) {
                logger.warn("This service gives the words of a sentence only once it answers it, so the bot"
                        + " cannot tell whether it is being spoken to: set conversation.realtime.wake_locally"
                        + " or service_turns to true");
            }
            plugin.getContext().getAudioService().registerReceiveHandler(guild, plugin,
                    new RealtimeReceiver(conversation, userId -> displayName(guild, userId)));
        }
        logger.info("Realtime conversation open in guild {} ({} decides turns)", guild.getId(),
                realtime.serviceDecidesTurns() ? "the service" : "the plugin");
        return true;
    }

    /**
     * How long after the last exchange a sentence meant for somebody else ends the session.
     *
     * <p>Close to what smart speakers allow for a follow-up, which is five to eight seconds.
     */
    private static final long MOVED_ON_MS = 8_000;

    /** How long one plugin's state may be: it is sent again with every request. */
    private static final int MAX_STATE_LENGTH = 400;

    /**
     * What the plugins say about this server right now, when the model may act on it.
     *
     * <p>Their words and not ours: this plugin knows nothing of what the others do.
     */
    private java.util.List<String> states(Guild guild) {
        if (!plugin.getSettings().chat().commandTools() || plugin.getCommands() == null) {
            return java.util.List.of();
        }
        return plugin.getCommands().getCommandService().getStates(guild).entrySet().stream().map(state -> {
            String line = state.getValue().replaceAll("\\s+", " ").strip();
            return state.getKey() + ": "
                    + (line.length() > MAX_STATE_LENGTH ? line.substring(0, MAX_STATE_LENGTH) + "..." : line);
        }).toList();
    }

    /** When each session was opened, for how long it lasted. */
    private final Map<String, Long> openedAt = new ConcurrentHashMap<>();

    private RealtimeConversation.Meter meter(String guildId) {
        fr.farmvivi.fluxcord.plugins.aiaudio.VoiceMetrics metrics = plugin.getVoiceMetrics();
        if (metrics == null) {
            return null;
        }
        return new RealtimeConversation.Meter() {
            @Override
            public void billed(RealtimeProtocol.Event.Usage usage,
                               fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn asker) {
                metrics.billed(usage, asker);
            }

            @Override
            public void firstWords(java.time.Duration waited) {
                metrics.firstWords(waited);
            }

            @Override
            public void failed(String message) {
                metrics.failed(message);
            }

            @Override
            public void compacted() {
                metrics.compacted(guildId);
            }
        };
    }

    /** Short enough to feel immediate, cheap enough to run forever; the same figure the segmenter uses. */
    private static final long TICK_MS = 250;

    /** Guilds whose receive handler this service registered, and must therefore give back. */
    private final java.util.Set<String> handlers = ConcurrentHashMap.newKeySet();

    /** One turn-closing timer per guild, so that closing a session can stop its own. */
    private final java.util.Map<String, java.util.concurrent.ScheduledFuture<?>> tickers =
            new ConcurrentHashMap<>();

    /**
     * Hands one packet to a guild's conversation, for a caller that owns the receive handler itself.
     *
     * @param guild  the guild
     * @param userId who is speaking
     * @param audio  the captured chunk
     */
    public void hear(Guild guild, String userId, fr.farmvivi.fluxcord.api.audio.PcmAudio audio) {
        RealtimeConversation conversation = conversations.get(guild.getId());
        if (conversation != null) {
            conversation.hear(userId, displayName(guild, userId), audio);
        }
    }

    /**
     * Whether the local transcriber keeps listening while a session is open, and only what is meant for the
     * bot is sent.
     *
     * <p>Needed by a service that answers as soon as a turn ends. MEASURED, 2026-12-20, on five Google models:
     * the words of a turn arrive once it is closed, and closing it is asking for the answer, so waiting for
     * the words to decide left the bot deaf after its first sentence. It is also the better arrangement: what
     * people say to each other never leaves the operator's machine.
     *
     * @return true when sentences are given with {@link #offer} rather than as a stream
     */
    public boolean judgesLocally() {
        AiSettings.RealtimeSettings realtime = plugin.getSettings().realtime();
        return realtime.wakeLocally() && !realtime.serviceDecidesTurns() && dialect(realtime).answersOnTurnEnd();
    }

    /**
     * Gives a guild's conversation a sentence the local transcriber heard, to answer if it is for the bot.
     *
     * @param guild the guild
     * @param turn  what was said and by whom
     * @param audio the recording of it
     */
    public void offer(Guild guild, fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn turn,
                      fr.farmvivi.fluxcord.api.audio.PcmAudio audio) {
        RealtimeConversation conversation = conversations.get(guild.getId());
        if (conversation != null) {
            conversation.offer(turn, audio);
        }
    }

    /**
     * Hands a guild's conversation a question it could not have heard, with the turns before it.
     *
     * @param guild    the guild
     * @param question what was asked, as the local transcription wrote it
     * @param audio    the recording of it, or null
     * @param history  what was said before, oldest first
     */
    public void ask(Guild guild, fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn question,
                    fr.farmvivi.fluxcord.api.audio.PcmAudio audio,
                    java.util.List<fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn> history) {
        RealtimeConversation conversation = conversations.get(guild.getId());
        if (conversation != null) {
            conversation.ask(question, judgesLocally() ? audio : null, history);
        }
    }

    /**
     * Says hello to whoever has just started a conversation.
     *
     * @param guild  the guild
     * @param userId who started it
     */
    public void greet(Guild guild, String userId) {
        RealtimeConversation conversation = conversations.get(guild.getId());
        AudioChannel channel = guild.getAudioManager().getConnectedChannel();
        if (conversation == null || channel == null) {
            return;
        }
        long now = clock.getAsLong();
        conversation.greet(userId, displayName(guild, userId), java.time.LocalTime.now(),
                memory.recentHistory(guild.getId(), channel.getId(), now - WakeGate.HISTORY_MS,
                        WakeGate.HISTORY_TURNS));
    }

    /**
     * Whether a guild's conversation still has a connection.
     *
     * <p>Different from {@link #isActive}: that one says a conversation object exists, this one says the
     * socket behind it is still there. A session that reached its age limit, or whose connection dropped, is
     * active and not alive — and that is precisely the state somebody has to notice.
     *
     * @param guild the guild
     * @return true while the session can still carry audio
     */
    public boolean isAlive(Guild guild) {
        RealtimeConversation conversation = conversations.get(guild.getId());
        return conversation != null && conversation.isOpen();
    }

    /**
     * @param guild the guild
     * @return when anything last happened on that conversation, or 0 when there is none
     */
    public long lastActivityMs(Guild guild) {
        RealtimeConversation conversation = conversations.get(guild.getId());
        return conversation == null ? 0L : conversation.lastActivityMs();
    }

    /**
     * One tick for one guild's conversation, if it is still there.
     *
     * <p>A scheduled task that throws is never run again, and this one has to survive a bad frame.
     */
    /**
     * How many turn-closing timers are alive.
     *
     * <p>Package-private for the test that there is one per open session and not one per session ever
     * opened. A leak of these is invisible from the outside - a stray timer finds no conversation and
     * returns - until sessions start closing and reopening several times a minute, which is what the model
     * being able to hang up made normal.
     *
     * @return the number of scheduled timers
     */
    int liveTickers() {
        return tickers.size();
    }

    private void tick(String guildId) {
        RealtimeConversation conversation = conversations.get(guildId);
        if (conversation == null) {
            return;
        }
        try {
            conversation.tick();
        } catch (RuntimeException e) {
            logger.warn("Closing a realtime turn failed in guild {}: {}", guildId, e.getMessage());
        }
    }

    /**
     * Closes the conversation in a guild.
     *
     * @param guild the guild
     * @return false when none was open
     */
    public boolean stop(Guild guild) {
        outputs.remove(guild.getId());
        RealtimeConversation conversation = conversations.remove(guild.getId());
        if (conversation == null) {
            return false;
        }
        // Only the handler this service registered: when the gate owns it, taking it away here would stop
        // the local transcriber from hearing anything ever again.
        if (handlers.remove(guild.getId())) {
            plugin.getContext().getAudioService().deregisterReceiveHandler(guild, plugin);
        }
        java.util.concurrent.ScheduledFuture<?> timer = tickers.remove(guild.getId());
        if (timer != null) {
            // false, not true: a tick already running is holding the conversation's own inbox, and
            // interrupting it there would leave the turn half closed.
            timer.cancel(false);
        }
        conversation.close();
        Long opened = openedAt.remove(guild.getId());
        if (opened != null && plugin.getVoiceMetrics() != null) {
            plugin.getVoiceMetrics().sessionClosed(java.time.Duration.ofMillis(clock.getAsLong() - opened));
        }
        return true;
    }

    /** @return true when a full-duplex conversation is open in this guild */
    public boolean isActive(Guild guild) {
        RealtimeConversation conversation = conversations.get(guild.getId());
        return conversation != null && conversation.isOpen();
    }

    private void report(MessageChannel output, String message) {
        if (output == null) {
            return;
        }
        try {
            // The red box a command error gets. This is a failure, and a failure written as prose in a
            // chat window reads as something the bot is saying rather than as something that went wrong.
            output.sendMessageEmbeds(MessageStyle.ERROR.embed(
                    plugin.getLanguage().getLanguageManager(),
                    plugin.getLanguage().getString("errors.realtime_failed", message))).queue();
        } catch (RuntimeException e) {
            logger.warn("Could not report a realtime failure: {}", e.getMessage());
        }
    }

    /**
     * The speaker's name as the others in the server see it.
     *
     * <p>Cache only: resolving a member over REST from the audio thread would blow the 20 ms frame budget, and a
     * missing name is not worth a request — the id is what identifies the turn anyway.
     */
    private String displayName(Guild guild, String userId) {
        Member member = guild.getMemberById(userId);
        return member == null ? userId : member.getEffectiveName();
    }

    /**
     * Remembers a turn, and writes it into the transcript channel when somebody asked for one.
     *
     * <p>Engaging diverts the audio away from the local transcriber, so for the whole length of a session it
     * was the only thing writing anything down and it was no longer hearing. A {@code /transcribe} running at
     * the time simply went quiet, which reads as the transcription having broken. The hosted service sends
     * its own transcription of what it hears — the setup asks for it, because this plugin reads it to decide
     * who was being addressed — so the words exist; they just had nowhere to go.
     *
     * <p>Only what people said is written. The bot's own answers are remembered, because the memory is the
     * conversation and the conversation has two sides, but {@code /transcribe} is a record of the room.
     */
    private void rememberAndWriteDown(Guild guild, fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn turn) {
        memory.remember(turn);
        SpeechRecognitionService speech = plugin.getSpeechRecognition();
        if (speech == null || turn.userId() == null || turn.userId().equals(botUserId())) {
            return;
        }
        speech.outputFor(guild).ifPresent(channel -> speech.post(channel, turn.speaker(), turn.text()));
    }

    private String botUserId() {
        var jda = plugin.getContext().getDiscordAPI().getJDA();
        return jda == null || jda.getSelfUser() == null ? "bot" : jda.getSelfUser().getId();
    }

    /**
     * Where a command the model runs should keep whatever text channel it keeps.
     *
     * @param guildId the guild
     * @return the channel this session was opened from, or empty when it was opened without one
     */
    public java.util.Optional<MessageChannel> outputFor(String guildId) {
        return java.util.Optional.ofNullable(outputs.get(guildId));
    }

    /** Closes every conversation. Safe to call twice. */
    public void shutdown() {
        conversations.values().forEach(RealtimeConversation::close);
        conversations.clear();
        // After the conversations, never before: closing one is work posted to the inbox, and a shut-down
        // executor would silently drop it, leaving the sockets open.
        owned.forEach(java.util.concurrent.ExecutorService::shutdown);
    }
}
