package fr.farmvivi.fluxcord.plugins.aiaudio;

import fr.farmvivi.fluxcord.api.audio.PcmAudio;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.SpeechToText;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.ConversationMemory;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.PersonaStore;
import fr.farmvivi.fluxcord.plugins.aiaudio.transcription.SpeechSegmenter;
import fr.farmvivi.fluxcord.plugins.aiaudio.transcription.TranscriptionSession;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import org.slf4j.Logger;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * Listens to a voice channel and turns what is said into text.
 *
 * <p>Three threads are involved, on purpose. JDA's audio thread only appends bytes to a buffer — it must
 * return well inside 20 ms. A scheduler decides when someone has stopped talking, since silence is an
 * absence of packets and never an event. A worker then makes the transcription request, which takes
 * hundreds of milliseconds and must not hold either of the other two up.
 */
public class SpeechRecognitionService {

    /** How often to look for utterances that are over. Short enough to feel immediate, cheap to run. */
    private static final long POLL_INTERVAL_MS = 250;

    private final AIAudioPlugin plugin;
    private final SpeechToText provider;
    private final ConversationMemory memory;
    private final Logger logger;
    private final LongSupplier clock;
    private final ScheduledExecutorService scheduler;
    private final ExecutorService worker;
    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    /**
     * @param plugin   the owning plugin, for its logger, settings and audio service
     * @param provider what turns speech into text
     * @param memory   where transcribed turns are recorded
     */
    public SpeechRecognitionService(AIAudioPlugin plugin, SpeechToText provider, ConversationMemory memory) {
        this(plugin, provider, memory, System::currentTimeMillis);
    }

    /**
     * @param clock the current time in milliseconds; injected so tests can drive the segmenter without
     *              waiting for real silence
     */
    SpeechRecognitionService(AIAudioPlugin plugin, SpeechToText provider, ConversationMemory memory,
                             LongSupplier clock) {
        this.plugin = plugin;
        this.provider = provider;
        this.memory = memory;
        this.logger = plugin.getLogger();
        this.clock = clock;
        this.scheduler = Executors.newSingleThreadScheduledExecutor(daemon("ai-audio-segmenter"));
        this.worker = Executors.newFixedThreadPool(2, daemon("ai-audio-stt"));
    }

    private static java.util.concurrent.ThreadFactory daemon(String name) {
        return runnable -> {
            Thread thread = new Thread(runnable, name);
            thread.setDaemon(true);
            return thread;
        };
    }

    /**
     * Starts transcribing a guild's voice channel.
     *
     * @param guild  the guild to listen to; the bot must already be connected to a voice channel
     * @param output where transcriptions are posted
     * @return false when this guild is already being transcribed
     */
    public boolean start(Guild guild, MessageChannel output) {
        AiSettings settings = plugin.getSettings();
        AtomicBoolean started = new AtomicBoolean();
        sessions.computeIfAbsent(guild.getId(), id -> {
            SpeechSegmenter segmenter = new SpeechSegmenter(settings.transcription().silence(), settings.transcription().maxSegment(),
                    settings.transcription().minSegment());
            TranscriptionSession handler = new TranscriptionSession(segmenter, clock);
            plugin.getContext().getAudioService().registerReceiveHandler(guild, plugin, handler);
            ScheduledFuture<?> poller = scheduler.scheduleWithFixedDelay(
                    () -> drain(guild), POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
            logger.info("Transcribing guild {} in {} (silence {}, max {})",
                    id, settings.transcription().language(), settings.transcription().silence(), settings.transcription().maxSegment());
            started.set(true);
            return new Session(output, segmenter, poller, handler);
        });
        return started.get();
    }

    /**
     * Sends a guild's audio somewhere other than the local transcriber.
     *
     * <p>What makes the economical arrangement possible: the local pipeline listens for free, and the
     * packets only start reaching a hosted service once the bot has been addressed. Whatever was half-said
     * when the diversion starts is dropped, because it has already been written down.
     *
     * @param guild     the guild
     * @param diversion where the packets go, or null to transcribe locally again
     * @return false when this guild is not being transcribed at all
     */
    public boolean divert(Guild guild, java.util.function.BiConsumer<String, PcmAudio> diversion) {
        Session session = sessions.get(guild.getId());
        if (session == null) {
            return false;
        }
        session.handler.divertTo(diversion);
        if (diversion != null) {
            session.segmenter.flush();
        }
        return true;
    }

    /**
     * @param guild the guild to look at
     * @return true when this guild's voice channel is being transcribed
     */
    public boolean isActive(Guild guild) {
        return sessions.containsKey(guild.getId());
    }

    /**
     * Writes one line of transcript, if anybody asked for it to be written.
     *
     * @param output where to write, or null to write nowhere
     */
    public void post(MessageChannel output, String speaker, String text) {
        if (output == null) {
            return;
        }
        try {
            output.sendMessage("**" + speaker + "** " + text).queue();
        } catch (RuntimeException e) {
            logger.warn("Could not post a transcription: {}", e.getMessage());
        }
    }

    /**
     * Starts or stops writing down what a guild says, without touching whether it is listened to.
     *
     * @param guild  the guild
     * @param output where to write, or null to keep listening silently
     * @return false when this guild is not being transcribed at all
     */
    public boolean setOutput(Guild guild, MessageChannel output) {
        Session session = sessions.get(guild.getId());
        if (session == null) {
            return false;
        }
        session.output = output;
        return true;
    }

    /**
     * @param guild the guild
     * @return where this guild's transcriptions are being posted, or empty when it is not being transcribed
     */
    public Optional<MessageChannel> outputFor(Guild guild) {
        Session session = sessions.get(guild.getId());
        return Optional.ofNullable(session == null ? null : session.output);
    }

    /**
     * Stops transcribing a guild, transcribing whatever was still buffered.
     *
     * @param guild the guild to stop listening to
     * @return false when this guild was not being transcribed
     */
    public boolean stop(Guild guild) {
        Session session = sessions.remove(guild.getId());
        if (session == null) {
            return false;
        }
        session.poller.cancel(false);
        plugin.getContext().getAudioService().deregisterReceiveHandler(guild, plugin);
        // The last sentence deserves to be transcribed too.
        session.segmenter.flush().forEach(segment -> submit(guild, session, segment));
        return true;
    }

    /**
     * The words the provider is told to expect, which always include the bot's own names.
     *
     * <p>Always, and not as a line in the configuration an operator has to remember, because the wake word
     * and the vocabulary are one feature: a bot woken by its name is never woken at all if the transcriber
     * writes "flux cord" for "Fluxcord". The failure is silent and looks like the gate being broken.
     *
     * @param guild         the server, whose nickname for the bot is one of those names
     * @param transcription the configured settings, whose own vocabulary comes first
     * @return the vocabulary to send, deduplicated
     */
    private java.util.List<String> vocabulary(Guild guild, AiSettings.TranscriptionSettings transcription) {
        java.util.List<String> words = new java.util.ArrayList<>(transcription.vocabulary());
        for (String name : expectedNames(guild)) {
            if (!words.contains(name)) {
                words.add(name);
            }
        }
        return java.util.List.copyOf(words);
    }

    /** The bot's names, and the configured wake words: one the transcriber cannot spell would wake nobody. */
    private java.util.List<String> expectedNames(Guild guild) {
        java.util.List<String> names = new java.util.ArrayList<>(plugin.transcriberNames(guild));
        for (String wakeWord : plugin.getSettings().chat().wakeWords()) {
            if (names.stream().noneMatch(wakeWord::equalsIgnoreCase)) {
                names.add(wakeWord);
            }
        }
        return names;
    }

    /** Called by the scheduler: closes finished utterances and hands them to the worker. */
    private void drain(Guild guild) {
        Session session = sessions.get(guild.getId());
        if (session == null) {
            return;
        }
        try {
            session.segmenter.poll(clock.getAsLong())
                    .forEach(segment -> submit(guild, session, segment));
        } catch (RuntimeException e) {
            // A scheduled task that throws is never run again; this one must survive a bad segment.
            logger.warn("Segmenting failed for guild {}: {}", guild.getId(), e.getMessage());
        }
    }

    private String transcribe(Guild guild, SpeechSegmenter.Segment segment,
                              AiSettings.TranscriptionSettings transcription) {
        VoiceMetrics metrics = plugin.getVoiceMetrics();
        long start = System.nanoTime();
        String outcome = "error";
        try {
            String text = provider.transcribe(segment.audio(), transcription.language(),
                    vocabulary(guild, transcription));
            outcome = text == null || text.isBlank() ? "nothing" : "text";
            return text;
        } finally {
            if (metrics != null) {
                metrics.transcribed(guild.getId(), outcome, java.time.Duration.ofNanos(System.nanoTime() - start));
            }
        }
    }

    private void submit(Guild guild, Session session, SpeechSegmenter.Segment segment) {
        worker.execute(() -> {
            try {
                AiSettings.TranscriptionSettings transcription = plugin.getSettings().transcription();
                if (tooQuietToBeSpeech(guild, segment, transcription)) {
                    return;
                }
                String text = transcribe(guild, segment, transcription);
                if (text == null || text.isBlank()) {
                    // A model that makes nothing of the audio answers an empty line, which is the right
                    // answer to a cough - but it left no trace at all in the log, and that is how a whole
                    // broken listening path looks exactly like a quiet channel. Four utterances were
                    // transcribed into nothing on 2026-10-03 and the only evidence was the absence of a
                    // reply. The audio's own shape is logged with it because when this happens to real
                    // speech, the audio is the suspect and not the model.
                    logger.debug("Nothing transcribed from {} spoken by {} in guild {}",
                            segment.audio(), segment.userId(), guild.getId());
                    return;
                }
                if (fr.farmvivi.fluxcord.plugins.aiaudio.conversation.Address.echoesTheNames(text,
                        expectedNames(guild))) {
                    // Before it is remembered: the next session would be told somebody kept calling the bot.
                    logger.debug("Only the names the transcriber was given, so nobody said it: {}", text.trim());
                    return;
                }
                publish(guild, session, segment.userId(), text.trim(), segment.audio());
            } catch (RuntimeException e) {
                logger.warn("Transcription failed for guild {}: {}", guild.getId(), e.getMessage());
            }
        });
    }


    /**
     * Whether this segment is too quiet to be somebody talking, and so must not be transcribed.
     *
     * <p>MEASURED twice, 2026-11-07: segments of 0.52 s and 0.58 s of microphone noise came back from the
     * local transcriber as exactly {@code "Fluxcord Chris"} - the vocabulary list of the request, word for
     * word and in order. The request tells the model "These names may occur, spelled exactly like this:
     * Fluxcord, Chris", and a general chat model given almost no signal answers with the only text it has.
     * That is a transcription nothing downstream can doubt: the words are the bot's own name, which is the
     * one thing the wake gate is looking for, so a hosted session opened and the bot said "Je suis la.
     * Qu'y a-t-il ?" into a room where nobody had spoken for 92 seconds.
     *
     * <p>{@code min_segment_ms} was already there for coughs and already missed this: at 400 ms, both
     * clips cleared it. Length is the wrong axis - half a second of real speech is a word, and two seconds
     * of noise is still noise. Amplitude is the right one, and it is the last place the difference is still
     * visible, which is why this happens before the request rather than on its answer.
     *
     * <p>The level is logged either way, and that is deliberate: it is the only way to tighten the
     * threshold from evidence instead of by feel, since what counts as quiet depends on the operator's
     * microphone and gain.
     */
    private boolean tooQuietToBeSpeech(Guild guild, SpeechSegmenter.Segment segment,
                                       AiSettings.TranscriptionSettings transcription) {
        if (segment.dbfs() >= transcription.minLoudnessDbfs()) {
            logger.debug("Segment of {} from {} measures {} dBFS, above the {} dBFS floor",
                    segment.audio().duration(), segment.userId(),
                    String.format(java.util.Locale.ROOT, "%.1f", segment.dbfs()),
                    transcription.minLoudnessDbfs());
            return false;
        }
        logger.debug("Dropped {} from {} in guild {}: {} dBFS is below the {} dBFS floor, too quiet to be"
                        + " speech - a transcriber handed this answers with the names it was told to expect",
                segment.audio().duration(), segment.userId(), guild.getId(),
                String.format(java.util.Locale.ROOT, "%.1f", segment.dbfs()),
                transcription.minLoudnessDbfs());
        return true;
    }

    /**
     * Records the turn and posts it, with the speaker's name as seen in that server.
     *
     * <p>The recording travels with the text as far as the conversation service, which is the only thing that
     * may want it: a model that can listen answers the voice rather than the transcript. It is not stored - the
     * memory keeps words, and keeping audio would mean keeping everything ever said in a voice channel.
     */
    private void publish(Guild guild, Session session, String userId, String text, PcmAudio audio) {
        String speaker = displayName(guild, userId);
        Optional<AudioChannel> channel = connectedChannel(guild);
        Turn turn = Turn.now(userId, speaker, guild.getId(), guild.getName(),
                channel.map(AudioChannel::getId).orElse(null),
                channel.map(AudioChannel::getName).orElse(null), text);
        memory.remember(turn);
        liftMood(guild, channel.map(AudioChannel::getId).orElse(null));
        // Remembered first, then offered for an answer: the model must see the sentence it is answering.
        if (plugin.getConversation() != null) {
            plugin.getConversation().onTranscription(guild, turn, audio);
        }
        logger.debug("[{}] {}: {}", guild.getId(), speaker, text);
        post(session.output, speaker, text);
    }

    /**
     * A sentence spoken in the channel makes the bot a little more lively.
     *
     * <p>This is a fallback, and an admittedly crude one: it is an activity counter wearing an emotion's name,
     * so the bot gets livelier while being told bad news. It only runs when {@code persona.mood.from_model} is
     * off — when it is on, the model reads the room after each answer instead, which is a judgement rather
     * than a count. The mood fades back on its own either way, so a channel that goes quiet calms down
     * without anything having to run.
     */
    private void liftMood(Guild guild, String channelId) {
        AiSettings.PersonaSettings persona = plugin.getSettings().persona();
        PersonaStore store = plugin.getPersonaStore();
        if (!persona.moodEnabled() || persona.moodFromModel() || store == null || channelId == null) {
            return;
        }
        store.nudgeMood(guild.getId(), channelId, persona.energyPerTurn(), 0, clock.getAsLong());
    }

    /**
     * The speaker's name as the others in the server see it.
     *
     * <p>Only the cache is consulted: resolving a member over REST from the audio path would block, and a
     * missing name is not worth a request — the id is what identifies the turn anyway.
     */
    private String displayName(Guild guild, String userId) {
        Member member = guild.getMemberById(userId);
        if (member != null) {
            return member.getEffectiveName();
        }
        var user = plugin.getContext().getDiscordAPI().getJDA() == null
                ? null : plugin.getContext().getDiscordAPI().getJDA().getUserById(userId);
        return user == null ? userId : user.getEffectiveName();
    }

    private Optional<AudioChannel> connectedChannel(Guild guild) {
        return Optional.ofNullable(guild.getAudioManager().getConnectedChannel());
    }

    /** Releases every session and stops the threads. Safe to call twice. */
    public void shutdown() {
        sessions.values().forEach(session -> {
            session.poller.cancel(false);
            session.segmenter.clear();
        });
        sessions.clear();
        scheduler.shutdownNow();
        worker.shutdownNow();
    }

    /** One guild being transcribed. */
    private static final class Session {
        /**
         * Where the words are written, or null to listen without writing anywhere.
         *
         * <p>Not final, and that is the point: listening and publishing are two decisions, not one.
         * {@code /converse} needs the bot to hear in order to answer, which is not a reason to narrate the
         * room into a text channel nobody asked to have narrated; {@code /transcribe} is the request for
         * the writing, and it may arrive while the listening is already running.
         */
        private volatile MessageChannel output;
        private final SpeechSegmenter segmenter;
        private final ScheduledFuture<?> poller;
        private final TranscriptionSession handler;

        private Session(MessageChannel output, SpeechSegmenter segmenter, ScheduledFuture<?> poller,
                        TranscriptionSession handler) {
            this.output = output;
            this.segmenter = segmenter;
            this.poller = poller;
            this.handler = handler;
        }
    }
}
