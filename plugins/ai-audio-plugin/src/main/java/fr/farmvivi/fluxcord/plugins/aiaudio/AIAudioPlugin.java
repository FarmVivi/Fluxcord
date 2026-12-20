package fr.farmvivi.fluxcord.plugins.aiaudio;

import fr.farmvivi.fluxcord.api.command.CommandBuilder;
import fr.farmvivi.fluxcord.api.command.CommandResult;
import fr.farmvivi.fluxcord.api.command.option.OptionChoice;
import fr.farmvivi.fluxcord.api.permissions.Permission;
import fr.farmvivi.fluxcord.api.permissions.PermissionDefault;
import fr.farmvivi.fluxcord.api.plugin.AbstractPlugin;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.AiEndpoint;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.OllamaSpeechToText;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.OpenAiChatModel;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.OpenAiSpeechToText;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.SpeechToText;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.WebSearch;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.OpenAiTextToSpeech;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.SearxngWebSearch;
import fr.farmvivi.fluxcord.plugins.aiaudio.commands.ForgetCommand;
import fr.farmvivi.fluxcord.plugins.aiaudio.commands.ConverseCommand;
import fr.farmvivi.fluxcord.plugins.aiaudio.commands.PersonaCommand;
import fr.farmvivi.fluxcord.plugins.aiaudio.commands.SilenceCommand;
import fr.farmvivi.fluxcord.plugins.aiaudio.commands.SpeakCommand;
import fr.farmvivi.fluxcord.plugins.aiaudio.commands.TranscribeCommand;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.ConversationMemory;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.NoteTaker;
import fr.farmvivi.fluxcord.plugins.aiaudio.conversation.AfterConversation;
import fr.farmvivi.fluxcord.plugins.aiaudio.conversation.ConversationService;
import fr.farmvivi.fluxcord.plugins.aiaudio.conversation.CommandTools;
import fr.farmvivi.fluxcord.plugins.aiaudio.conversation.MemoryTools;
import fr.farmvivi.fluxcord.plugins.aiaudio.conversation.NoteTools;
import fr.farmvivi.fluxcord.plugins.aiaudio.conversation.ToolSource;
import fr.farmvivi.fluxcord.plugins.aiaudio.conversation.WebSearchTools;
import fr.farmvivi.fluxcord.plugins.aiaudio.realtime.RealtimeService;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.MoodReader;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.PersonaStore;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.RoomReader;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

/**
 * Voice AI for Fluxcord: the bot speaks in a voice channel, and writes down what it hears.
 *
 * <p>Everything reaches the AI over the OpenAI HTTP API, which is what OpenAI and the self-hosted servers
 * both speak, so where the models run is a matter of configuration rather than of code — the hosted APIs,
 * a machine on the LAN, or a service beside the bot in the cluster. Nothing here is native and nothing is
 * bundled, so the plugin jar stays small and runs the same in a container.
 *
 * <p>What works today: {@code /speak}, {@code /silence}, {@code /transcribe} and {@code /forget}.
 * Answering out loud on its own — the actual goal — is the next step, and this is the groundwork for it:
 * transcription gives the AI its ears, speech its voice, and {@link ConversationMemory} the context of who
 * is talking and what has been said.
 */
public class AIAudioPlugin extends AbstractPlugin {

    /** The permission nodes, named once: they appear at registration and again on each command. */
    public static final String PERM_TRANSCRIBE = "transcribe";
    public static final String PERM_TTS = "tts";
    public static final String PERM_ADMIN = "admin";

    private SpeechRecognitionService speechRecognition;
    private TextToSpeechService textToSpeech;
    private ConversationMemory memory;
    /** Remembers which channels were being listened to, so a restart resumes rather than ends them. */
    private SessionPersistence sessions;
    private AfterConversation afterConversation;
    private VoiceMetrics voiceMetrics;
    private boolean persistenceEnabled = true;
    private long persistenceTtlMillis = 3_600_000L;
    /** How often the listening state is written down while the bot runs; see {@link #onPostEnable()}. */
    private long persistenceSaveIntervalSeconds = 30L;
    private PersonaStore personaStore;
    private ConversationService conversation;
    private RealtimeService realtime;
    private HttpClient http;
    private fr.farmvivi.fluxcord.plugins.aiaudio.conversation.WakeGate wakeGate;
    /** One thread, one tick a second: closing an idle session is not latency-sensitive. */
    private final java.util.concurrent.ScheduledExecutorService gateTicker =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "ai-audio-wake-gate");
                thread.setDaemon(true);
                return thread;
            });

    private AiSettings settings = AiSettings.defaults();

    @Override
    public void onPreEnable() {
        // Permissions have to exist before any command referring to them is registered.
        registerPermission(PERM_TRANSCRIBE, "Allows transcribing a voice channel", PermissionDefault.TRUE);
        registerPermission(PERM_TTS, "Allows making the bot speak", PermissionDefault.TRUE);
        registerPermission(PERM_ADMIN, "Allows clearing what the bot remembers of a server",
                PermissionDefault.OP);
        logger.debug("AI Audio permissions registered: {}", getPermissions().getRegisteredPermissions());
    }

    @Override
    public void onEnable() {
        settings = AiSettings.from(getConfiguration(), logger);
        initializeServices();
        registerCommands();
        getContext().getEventManager().registerListener(new VoiceLeaveListener(this), this);

        // Read straight from the configuration rather than through AiSettings: this is about surviving a
        // restart, not about how the bot listens, and AiSettings is already a large record.
        persistenceEnabled = getConfiguration().getBoolean("conversation.persistence.enabled", true);
        int ttlSeconds = getConfiguration().getInt("conversation.persistence.ttl_seconds", 3600);
        persistenceTtlMillis = ttlSeconds <= 0 ? 0L : ttlSeconds * 1000L;
        persistenceSaveIntervalSeconds =
                getConfiguration().getInt("conversation.persistence.save_interval_seconds", 30);
        sessions = new SessionPersistence(this, getStorage(), logger, System::currentTimeMillis);

        if (settings.synthesisNeedsKey() || settings.transcriptionNeedsKey()) {
            logger.warn("No API key configured for api.openai.com; set one, or point "
                    + "speech_to_text.base_url / text_to_speech.base_url at your own server");
        }
        logger.info("AI Audio persona: {} ({}), tone {}, language {}, mood {}",
                settings.persona().persona().name(), settings.persona().persona().traitsAsText(),
                settings.persona().persona().tone(), settings.persona().persona().language().toLanguageTag(),
                settings.persona().moodEnabled() ? "on" : "off");
        logger.info("AI Audio enabled: transcription {} via {} ({}), speech {} (voice {}), memory {}",
                settings.transcription().endpoint().model(), settings.transcription().api(), settings.transcription().language(),
                settings.speech().endpoint().model(), settings.speech().voice(),
                memory.isDisabled() ? "off" : settings.memory().channelTurns() + "/" + settings.memory().serverTurns()
                        + "/" + settings.memory().userTurns() + " turns per channel/server/person");
    }

    /**
     * Puts the bot back in the voice channels it was listening to before the restart.
     *
     * <p>Runs here rather than in {@code onEnable} because JDA is only connected by this point, and a guild
     * cannot be rejoined before its guilds exist.
     */
    @Override
    public void onPostEnable() {
        if (sessions == null || !persistenceEnabled) {
            return;
        }
        sessions.restore(getContext().getDiscordAPI().getJDA(), persistenceTtlMillis);

        // And from here on, keep writing it down. onDisable covers a graceful stop - a SIGTERM, a normal
        // Kubernetes redeploy - and nothing else: an OOM kill runs no shutdown hook, and the pod has a
        // memory limit. Until this existed, the bot came back from one having forgotten it was listening,
        // which is the failure nobody notices in a channel that happens to be quiet. The music plugin has
        // autosaved for the same reason since the beginning.
        //
        // Cheap because the save is quiet: it writes only when a guild's state actually changed, or when
        // its timestamp is halfway to the TTL. Riding the gate's thread rather than starting another, since
        // both are the same kind of work - a tick that is not latency-sensitive.
        if (persistenceSaveIntervalSeconds > 0) {
            gateTicker.scheduleWithFixedDelay(this::saveSessions, persistenceSaveIntervalSeconds,
                    persistenceSaveIntervalSeconds, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    /** The periodic save, guarded so that one failure does not kill the scheduled task. */
    private void saveSessions() {
        try {
            sessions.save(getContext().getDiscordAPI().getJDA(), persistenceTtlMillis);
        } catch (RuntimeException e) {
            // scheduleWithFixedDelay cancels the task on a thrown exception, silently, and then nothing is
            // ever saved again - the one failure mode worse than not having the autosave at all.
            logger.debug("Periodic listening-state save failed", e);
        }
    }

    @Override
    public void onDisable() {
        // Before anything is torn down: the state is read from the live services, and shutdown() empties
        // them. The music plugin saves at the same point and for the same reason.
        if (sessions != null && persistenceEnabled) {
            sessions.save(getContext().getDiscordAPI().getJDA(), persistenceTtlMillis);
        }
        if (wakeGate != null) {
            wakeGate.shutdown();
        }
        gateTicker.shutdownNow();
        // Idempotent: a failed enable, a reload and a shutdown all land here.
        if (speechRecognition != null) {
            speechRecognition.shutdown();
            speechRecognition = null;
        }
        if (realtime != null) {
            // Before the speech service: a conversation that is still open would keep queueing audio.
            realtime.shutdown();
            realtime = null;
        }
        if (afterConversation != null) {
            afterConversation.shutdown();
            afterConversation = null;
        }
        if (conversation != null) {
            conversation.shutdown();
            conversation = null;
        }
        if (textToSpeech != null) {
            textToSpeech.shutdown();
            textToSpeech = null;
        }
        if (http != null) {
            http.close();
            http = null;
        }
        memory = null;
        personaStore = null;
        logger.info("AI Audio disabled");
    }

    /**
     * Builds the services, in the order their dependencies require: one HTTP client, the two providers
     * reading their own endpoint, the memory, then the services that use them.
     */
    private void initializeServices() {
        voiceMetrics = new VoiceMetrics(getMetrics(), logger, settings.realtime().prices(), settings.realtime().model());
        http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
        memory = new ConversationMemory(getStorage(), settings.memory().channelTurns(), settings.memory().serverTurns(),
                settings.memory().userTurns(), settings.memory().notes());
        personaStore = new PersonaStore(getStorage(), settings.persona().persona());
        textToSpeech = new TextToSpeechService(this,
                new OpenAiTextToSpeech(settings.speech().endpoint(), http));
        List<ToolSource> tools = new java.util.ArrayList<>(webSearchTools());
        tools.addAll(commandTools());
        tools = List.copyOf(tools);
        conversation = new ConversationService(this,
                new OpenAiChatModel(settings.chat().endpoint(), http, settings.chat().temperature(),
                        settings.chat().reasoningEffort(), settings.chat().toolReasoningEffort(),
                        settings.chat().audio()), memory, tools);
        afterConversation = lookingBack();
        List<ToolSource> realtimeTools = new java.util.ArrayList<>(tools);
        realtimeTools.add(new NoteTools(memory.notes()));
        if (settings.chat().memoryTools()) {
            realtimeTools.add(new MemoryTools(memory));
        }
        realtime = new RealtimeService(this, memory, realtimeTools);
        // The transcription service feeds the conversation, so it is built last.
        speechRecognition = new SpeechRecognitionService(this, speechToText(), memory);
        wakeGate = buildWakeGate();
    }

    /**
     * What learns from a conversation once it is over.
     *
     * <p>Asks the chat model, which is the local one in the arrangement this was made for, and cold: the same
     * conversation should give the same notes.
     */
    private AfterConversation lookingBack() {
        OpenAiChatModel model = new OpenAiChatModel(settings.chat().endpoint(), http, NOTE_TEMPERATURE,
                settings.chat().reasoningEffort());
        RoomReader room = new RoomReader(this, memory, new MoodReader(model), System::currentTimeMillis);
        return new AfterConversation(logger, new NoteTaker(model, memory.notes()),
                // The turn-based path has read the room after each answer already.
                turn -> {
                    if (settings.realtime().isUsable()) {
                        room.read(turn.guildId(), turn.channelId());
                    }
                },
                () -> {
                    var jda = getContext().getDiscordAPI().getJDA();
                    return jda == null || jda.getSelfUser() == null ? "bot" : jda.getSelfUser().getId();
                },
                settings.persona().persona().language(),
                java.util.concurrent.Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "ai-audio-after-conversation");
                    thread.setDaemon(true);
                    return thread;
                }));
    }

    private static final double NOTE_TEMPERATURE = 0.2;

    /**
     * What wakes the bot in a server: the name people see there.
     *
     * <p>The persona's name counts only when it is part of that one, or when there is nothing else. Where the
     * bot is called something different nobody uses it, and it still woke the bot: the transcriber writes the
     * names it was given into sounds it cannot make out, and one of them was enough.
     *
     * @param guild the server, for the nickname; null for the persona name alone
     * @return the names, longest first so that "Fluxcord Bot" is tried before "Fluxcord"
     */
    public java.util.List<String> botNames(net.dv8tion.jda.api.entities.Guild guild) {
        return namesThatWake(settings == null ? null : settings.persona().persona().name(),
                transcriberNames(guild));
    }

    /** The rule of {@link #botNames}, apart from Discord. */
    static java.util.List<String> namesThatWake(String persona, java.util.List<String> all) {
        if (persona == null || all.stream().allMatch(persona::equals)) {
            return all;
        }
        String alias = persona.toLowerCase(java.util.Locale.ROOT);
        boolean partOfAnother = all.stream().filter(name -> !name.equals(persona))
                .anyMatch(name -> name.toLowerCase(java.util.Locale.ROOT).contains(alias));
        return partOfAnother ? all : all.stream().filter(name -> !name.equals(persona)).toList();
    }

    /**
     * Every name the transcriber is told to expect: the one people see in this server, and the persona's.
     *
     * <p>Both, even when only one wakes the bot. Given noise, a general model answers with the whole list, and
     * two names in a row are recognisable as that ({@code Address.echoesTheNames}) where a single one would
     * look like somebody calling. MEASURED, 2026-12-20: 12 noise clips of 12 came back as the list.
     *
     * @param guild the server, for the nickname; null for the persona name alone
     * @return the names, longest first
     */
    public java.util.List<String> transcriberNames(net.dv8tion.jda.api.entities.Guild guild) {
        java.util.List<String> names = new java.util.ArrayList<>();
        if (settings != null && settings.persona().persona().name() != null) {
            names.add(settings.persona().persona().name());
        }
        if (guild != null) {
            try {
                net.dv8tion.jda.api.entities.SelfMember self = guild.getSelfMember();
                if (self != null) {
                    names.add(self.getEffectiveName());
                }
            } catch (RuntimeException e) {
                // A guild whose self member is not cached is not worth failing a transcription over.
                getLogger().debug("Could not read the bot's name in guild {}", guild.getId());
            }
        }
        names.sort(java.util.Comparator.comparingInt(String::length).reversed());
        return java.util.List.copyOf(names);
    }

    /**
     * The gate that decides when a hosted session is worth opening.
     *
     * <p>Always built, even when no realtime service is configured: it simply never engages. That keeps
     * every caller free of a null check and the decision in one place — the settings.
     */
    private fr.farmvivi.fluxcord.plugins.aiaudio.conversation.WakeGate buildWakeGate() {
        var gate = new fr.farmvivi.fluxcord.plugins.aiaudio.conversation.WakeGate(
                getLogger(), System::currentTimeMillis, memory,
                new fr.farmvivi.fluxcord.plugins.aiaudio.conversation.WakeGate.Engagement(
                        (guild, output) -> realtime.start(guild, output, false),
                        realtime::stop,
                        // Nothing to divert when the local transcriber stays in charge of listening.
                        (guild, diversion) -> diversion != null && realtime.judgesLocally()
                                || speechRecognition.divert(guild, diversion),
                        realtime::hear,
                        realtime::ask,
                        realtime::lastActivityMs,
                        realtime::isAlive),
                settings.realtime().engageWindow().toMillis());
        gateTicker.scheduleWithFixedDelay(() -> {
            try {
                gate.tick();
            } catch (RuntimeException e) {
                // A scheduled task that throws is never run again, and this one has to outlive a bad frame.
                getLogger().warn("Closing an idle hosted session failed: {}", e.getMessage());
            }
        }, 1, 1, java.util.concurrent.TimeUnit.SECONDS);
        return gate;
    }

    /** @return the gate deciding when the hosted session listens, never null */
    public fr.farmvivi.fluxcord.plugins.aiaudio.conversation.WakeGate getWakeGate() {
        return wakeGate;
    }

    /** @return the shared HTTP client, which the realtime session builds its WebSocket from */
    public HttpClient getHttp() {
        return http;
    }

    /**
     * The tool groups beyond the memory.
     *
     * <p>Empty unless an operator both switched search on and said which instance to use: there is no default
     * instance, because a default would send what a voice channel says to somebody else's server.
     *
     * @return the configured groups, in the order they are offered to the model
     */
    private List<ToolSource> webSearchTools() {
        AiSettings.WebSearchSettings search = settings.webSearch();
        if (!search.isUsable()) {
            if (search.enabled()) {
                getLogger().warn("Web search is enabled but web_search.base_url is empty;"
                        + " the model will not be offered it");
            }
            return List.of();
        }
        WebSearch backend = switch (search.api()) {
            case SEARXNG -> new SearxngWebSearch(search.baseUrl(), search.apiKey(), search.timeout(), http,
                    search.language(), search.safeSearch());
        };
        getLogger().info("Web search enabled through {}", search.api());
        return List.of(new WebSearchTools(backend, search.maxResults()));
    }

    /**
     * The bot's own commands, offered to the model when the configuration allows it.
     *
     * <p>Off by default, and that is the right default: it lets a sentence nobody typed reach the command
     * pipeline. It is safe in the sense that matters — every invocation runs with the asker's permissions,
     * not the bot's — but an operator should decide to switch it on.
     *
     * @return the group, or nothing when {@code conversation.command_tools} is off
     */
    private List<ToolSource> commandTools() {
        if (!settings.chat().commandTools()) {
            return List.of();
        }
        getLogger().info("The model may run commands, with the permissions of whoever asks");
        return List.of(new CommandTools(
                getCommands().getCommandService(),
                guildId -> java.util.Optional.ofNullable(
                        getContext().getDiscordAPI().getJDA().getGuildById(guildId)),
                // Whichever path is actually answering. Asking only the turn-based service meant that a
                // command run from a realtime session was handed no channel at all - and "play" then died
                // on a null one, ten times over for a request for ten tracks, which is what made "add me
                // ten titles" add nothing. Realtime first because when both exist it is the one talking.
                turn -> java.util.Optional.ofNullable(realtime)
                        .flatMap(service -> service.outputFor(turn.guildId()))
                        .or(() -> java.util.Optional.ofNullable(conversation)
                                .flatMap(service -> service.outputFor(turn.guildId()))),
                settings.persona().persona().language()));
    }

    /**
     * The transcription client the configuration asked for.
     *
     * @return a client for {@code POST /audio/transcriptions}, or one that asks a multimodal model over
     *         Ollama's {@code /api/chat} when that is where the models live
     */
    private SpeechToText speechToText() {
        return switch (settings.transcription().api()) {
            case OPENAI -> new OpenAiSpeechToText(settings.transcription().endpoint(), http);
            case OLLAMA -> new OllamaSpeechToText(settings.transcription().endpoint(), http);
        };
    }

    private void registerCommands() {
        command("speak", builder -> builder
                .permission(permissionKey(PERM_TTS))
                .cooldown(getConfiguration().getInt("request.cooldown_seconds", 0))
                .stringOption("text", text("commands.speak.option.text"), true)
                .stringOption("voice", text("commands.speak.option.voice"), false)
                .executor((ctx, cmd) -> {
                    new SpeakCommand(this).execute(ctx, ctx.getRequiredOption("text"),
                            ctx.getOption("voice", null));
                    return CommandResult.success();
                }));

        command("silence", builder -> builder
                .permission(permissionKey(PERM_TTS))
                .executor((ctx, cmd) -> {
                    new SilenceCommand(this).execute(ctx);
                    return CommandResult.success();
                }));

        command("transcribe", builder -> builder
                .permission(permissionKey(PERM_TRANSCRIBE))
                .stringOption("action", text("commands.transcribe.option.action"), true,
                        choice("commands.transcribe.start", TranscribeCommand.START),
                        choice("commands.transcribe.stop", TranscribeCommand.STOP))
                .executor((ctx, cmd) -> {
                    new TranscribeCommand(this).execute(ctx, ctx.getRequiredOption("action"));
                    return CommandResult.success();
                }));

        command("converse", builder -> builder
                .permission(permissionKey(PERM_TRANSCRIBE))
                .stringOption("action", text("commands.converse.option.action"), true,
                        choice("commands.converse.start", ConverseCommand.START),
                        choice("commands.converse.stop", ConverseCommand.STOP))
                .executor((ctx, cmd) -> {
                    new ConverseCommand(this).execute(ctx, ctx.getRequiredOption("action"));
                    return CommandResult.success();
                }));

        // Showing the persona is open; setting and resetting it check the admin permission themselves,
        // because only some of the actions need it.
        command("persona", builder -> builder
                .stringOption("action", text("commands.persona.option.action"), false,
                        choice("commands.persona.show", PersonaCommand.SHOW),
                        choice("commands.persona.set", PersonaCommand.SET),
                        choice("commands.persona.reset", PersonaCommand.RESET))
                .stringOption("field", text("commands.persona.option.field"), false,
                        choice("commands.persona.field.name", PersonaCommand.FIELD_NAME),
                        choice("commands.persona.field.traits", PersonaCommand.FIELD_TRAITS),
                        choice("commands.persona.field.tone", PersonaCommand.FIELD_TONE),
                        choice("commands.persona.field.language", PersonaCommand.FIELD_LANGUAGE),
                        choice("commands.persona.field.instructions", PersonaCommand.FIELD_INSTRUCTIONS),
                        choice("commands.persona.field.mood", PersonaCommand.FIELD_MOOD))
                .stringOption("value", text("commands.persona.option.value"), false)
                .stringOption("scope", text("commands.persona.option.scope"), false,
                        choice("commands.persona.scope.server", PersonaCommand.SCOPE_SERVER),
                        choice("commands.persona.scope.channel", PersonaCommand.SCOPE_CHANNEL))
                .executor((ctx, cmd) -> {
                    new PersonaCommand(this).execute(ctx,
                            ctx.getOption("action", PersonaCommand.SHOW),
                            ctx.getOption("field", null),
                            ctx.getOption("value", null),
                            ctx.getOption("scope", PersonaCommand.SCOPE_SERVER));
                    return CommandResult.success();
                }));

        // No permission here: erasing one's own history is always allowed. The wider scopes check the
        // admin permission themselves, since only some of the choices need it.
        command("forget", builder -> builder
                .stringOption("scope", text("commands.forget.option.scope"), false,
                        choice("commands.forget.me", ForgetCommand.ME),
                        choice("commands.forget.channel", ForgetCommand.CHANNEL),
                        choice("commands.forget.server", ForgetCommand.SERVER))
                .executor((ctx, cmd) -> {
                    new ForgetCommand(this).execute(ctx, ctx.getOption("scope", ForgetCommand.ME));
                    return CommandResult.success();
                }));
    }

    /** Fills in what every command of this plugin shares: its name, description and category. */
    private void command(String name, Consumer<CommandBuilder> configurer) {
        getCommands().registerCommand(builder -> {
            builder.name(name)
                    .description(text("commands." + name + ".description"))
                    .category("AI Audio")
                    // Every command here answers the person who ran it and nobody else: what the bot is
                    // listening to, who it is being, what it has forgotten. None of it belongs in the
                    // channel's history.
                    .ephemeral(true);
            configurer.accept(builder);
        });
    }

    /** A named choice whose label is translated and whose value is what the executor receives. */
    private OptionChoice<String> choice(String labelKey, String value) {
        return OptionChoice.of(text(labelKey), value);
    }

    /** A translated string in the bot's default locale, for the texts Discord stores once. */
    /** @return one of this plugin's translated strings */
    private String text(String key) {
        return getLanguage().getString(key);
    }

    private void registerPermission(String node, String description, PermissionDefault defaultValue) {
        getPermissions().registerPermission(new AiPermission(permissionKey(node), description, defaultValue));
    }

    /** @return the fully qualified name of one of this plugin's permission nodes */
    public String permissionKey(String node) {
        return getId() + "." + node;
    }

    /** @return the settings read from {@code config.yml} at enable time */
    public AiSettings getSettings() {
        return settings;
    }

    /** @return the transcription service, or null before {@code onEnable} */
    public SpeechRecognitionService getSpeechRecognition() {
        return speechRecognition;
    }

    /** @return the speech service, or null before {@code onEnable} */
    public TextToSpeechService getTextToSpeech() {
        return textToSpeech;
    }

    /** @return the service that answers out loud, or null before {@code onEnable} */
    /** @return the full-duplex conversations, one per guild; never null once the plugin has loaded */
    public RealtimeService getRealtime() {
        return realtime;
    }

    public ConversationService getConversation() {
        return conversation;
    }

    /** @return the persona and mood store, or null before {@code onEnable} */
    public PersonaStore getPersonaStore() {
        return personaStore;
    }

    /** @return what counts the cost and the delays, or null before {@code onEnable} */
    public VoiceMetrics getVoiceMetrics() {
        return voiceMetrics;
    }

    /** @return what learns from conversations once they are over, or null before {@code onEnable} */
    public AfterConversation getAfterConversation() {
        return afterConversation;
    }

    /** @return what the bot remembers of the conversations, or null before {@code onEnable} */
    public ConversationMemory getMemory() {
        return memory;
    }

    /** Minimal {@link Permission} carrier; the plugin only needs a name, a description and a default. */
    private record AiPermission(String name, String description, PermissionDefault defaultValue)
            implements Permission {

        @Override
        public String getName() {
            return name;
        }

        @Override
        public String getDescription() {
            return description;
        }

        @Override
        public PermissionDefault getDefault() {
            return defaultValue;
        }
    }
}
