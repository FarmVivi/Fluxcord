package fr.farmvivi.fluxcord.plugins.aiaudio.conversation;

import fr.farmvivi.fluxcord.api.discord.DiscordAPI;
import fr.farmvivi.fluxcord.api.language.PluginLanguageAdapter;
import fr.farmvivi.fluxcord.api.plugin.PluginContext;
import fr.farmvivi.fluxcord.api.storage.PluginDataStorageAdapter;
import fr.farmvivi.fluxcord.plugins.aiaudio.AIAudioPlugin;
import fr.farmvivi.fluxcord.plugins.aiaudio.AiSettings;
import fr.farmvivi.fluxcord.plugins.aiaudio.TextToSpeechService;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.AiEndpoint;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.AiRequestException;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.ChatAudio;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.ChatModel;
import fr.farmvivi.fluxcord.api.audio.PcmAudio;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.ConversationMemory;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.Mood;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.Persona;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.PersonaSnapshot;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.PersonaStore;
import fr.farmvivi.fluxcord.plugins.aiaudio.testing.MemoryDataStorage;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.SelfUser;
import net.dv8tion.jda.api.entities.User;
import net.dv8tion.jda.api.entities.channel.middleman.MessageChannel;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.managers.AudioManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import net.dv8tion.jda.api.entities.MessageEmbed;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * The turn that makes the bot answer: a transcribed sentence in, spoken words out.
 *
 * <p>Most of these tests are about the guards, because that is where the behaviour lives — answering everything
 * said in a busy channel is the failure mode, not the feature. The model is a lambda and the clock is injected,
 * so nothing here waits or reaches the network.
 */
class ConversationServiceTest {

    private static final String GUILD_ID = "g1";
    private static final String CHANNEL_ID = "c1";
    private static final String BOT_ID = "bot-1";
    /** The budget a round offering tools gets, which must not be the one a spoken answer gets. */
    private static final int TOOL_TOKENS = 600;
    private static final long NOW = 1_000_000L;

    private AIAudioPlugin plugin;
    private TextToSpeechService tts;
    private ConversationMemory memory;
    private PersonaStore personaStore;
    private Guild guild;
    private AudioManager audioManager;
    private ConversationService conversation;
    private final AtomicReference<List<ChatModel.Message>> asked = new AtomicReference<>();
    /** What the model was offered on each call, so a withheld tool list can be asserted. */
    private final List<List<ChatModel.Tool>> offered = new CopyOnWriteArrayList<>();
    /** The token budget each round was given, so the tool round and the answering round can be told apart. */
    private final List<Integer> budgets = new CopyOnWriteArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();

    @BeforeEach
    void setUp() {
        PluginDataStorageAdapter storage =
                new PluginDataStorageAdapter("ai-audio-plugin", new MemoryDataStorage());
        memory = new ConversationMemory(storage, 20, 20, 20);
        personaStore = new PersonaStore(storage,
                new Persona("Fluxcord", List.of(), "neutre", Locale.FRANCE, ""));

        tts = mock(TextToSpeechService.class);
        when(tts.speak(any(), anyString(), any()))
                .thenReturn(CompletableFuture.completedFuture(new PcmAudio(new byte[4], 48_000, 2)));

        SelfUser self = mock(SelfUser.class);
        when(self.getId()).thenReturn(BOT_ID);
        JDA jda = mock(JDA.class);
        when(jda.getSelfUser()).thenReturn(self);
        DiscordAPI discordAPI = mock(DiscordAPI.class);
        when(discordAPI.getJDA()).thenReturn(jda);
        PluginContext context = mock(PluginContext.class);
        when(context.getDiscordAPI()).thenReturn(discordAPI);

        plugin = mock(AIAudioPlugin.class);
        when(plugin.getLogger()).thenReturn(LoggerFactory.getLogger("conversation-test"));
        when(plugin.getContext()).thenReturn(context);
        when(plugin.getTextToSpeech()).thenReturn(tts);
        when(plugin.getPersonaStore()).thenReturn(personaStore);
        when(plugin.getSettings()).thenReturn(settings(true, ""));

        AudioChannelUnion channel = mock(AudioChannelUnion.class);
        when(channel.getId()).thenReturn(CHANNEL_ID);
        when(channel.getName()).thenReturn("General");
        when(channel.getMembers()).thenReturn(List.of());
        audioManager = mock(AudioManager.class);
        when(audioManager.getConnectedChannel()).thenReturn(channel);
        guild = mock(Guild.class);
        when(guild.getId()).thenReturn(GUILD_ID);
        when(guild.getName()).thenReturn("My Server");
        when(guild.getAudioManager()).thenReturn(audioManager);
        // Faithful to the API: Guild.getSelfMember() is @Nonnull and JDA always has it cached, so a
        // double that answers null would be testing a state that cannot happen.
        net.dv8tion.jda.api.entities.SelfMember selfMember =
                mock(net.dv8tion.jda.api.entities.SelfMember.class);
        when(selfMember.getEffectiveName()).thenReturn("Fluxcord");
        when(guild.getSelfMember()).thenReturn(selfMember);
        when(channel.getGuild()).thenReturn(guild);
    }

    @AfterEach
    void tearDown() {
        if (conversation != null) {
            conversation.shutdown();
        }
    }

    private AiSettings settings(boolean enabled, String wakeWord) {
        return settings(enabled, wakeWord, false, 3);
    }

    private AiSettings settings(boolean enabled, String wakeWord, boolean memoryTools, int maxToolRounds) {
        return settings(enabled, wakeWord, memoryTools, maxToolRounds, ChatAudio.off());
    }

    private AiSettings settings(boolean enabled, String wakeWord, boolean memoryTools, int maxToolRounds,
                                ChatAudio audio) {
        AiEndpoint local = new AiEndpoint("http://localhost:11434/v1", "", "m", Duration.ofSeconds(5));
        return AiSettings.defaults()
                .withTranscription(new AiSettings.TranscriptionSettings(local, AiSettings.SpeechApi.OLLAMA,
                        "fr-FR", Duration.ofSeconds(1), Duration.ofSeconds(20), Duration.ofMillis(400)))
                .withSpeech(new AiSettings.SpeechSettings(local, "alloy", 100, 80, 1000))
                .withMemory(new AiSettings.MemorySettings(20, 20, 20))
                .withPersona(persona(false))
                .withChat(new AiSettings.ChatSettings(local, enabled, wakeWord, 8, 120, 0.7, "none", "low", memoryTools, maxToolRounds, audio, TOOL_TOKENS));
    }

    /**
     * The persona settings, with the mood reading off unless a test is about it.
     *
     * <p>Reading the room is a second model call per answered turn, so leaving it on would add a phantom call
     * to every other test here and shift the scripted answers.
     */
    private static AiSettings.PersonaSettings persona(boolean moodFromModel) {
        return new AiSettings.PersonaSettings(
                AiSettings.PersonaSettings.defaults().persona(), true,
                AiSettings.PersonaSettings.DEFAULT_ENERGY_PER_TURN, moodFromModel, 100);
    }

    /** Settings whose mood is read by the model, at full weight so the assertion is exact. */
    private AiSettings settingsReadingTheMood() {
        AiEndpoint local = new AiEndpoint("http://localhost:11434/v1", "", "m", Duration.ofSeconds(5));
        return AiSettings.defaults()
                .withTranscription(new AiSettings.TranscriptionSettings(local, AiSettings.SpeechApi.OLLAMA,
                        "fr-FR", Duration.ofSeconds(1), Duration.ofSeconds(20), Duration.ofMillis(400)))
                .withSpeech(new AiSettings.SpeechSettings(local, "alloy", 100, 80, 1000))
                .withMemory(new AiSettings.MemorySettings(20, 20, 20))
                .withPersona(persona(true))
                .withChat(new AiSettings.ChatSettings(local, true, "", 8, 120, 0.7, "none", "low", false, 3, ChatAudio.off(), TOOL_TOKENS));
    }

    /** A service whose model answers {@code reply} and records what it was asked. */
    private ConversationService serviceAnswering(String reply) {
        return serviceAnswering(List.of(ChatModel.Answer.spoken(reply)));
    }

    /**
     * A service whose model gives one scripted answer per call, and records what it was asked each time.
     *
     * <p>Several answers is how a tool round is expressed: the first asks for a lookup, the next one speaks.
     */
    private ConversationService serviceAnswering(List<ChatModel.Answer> answers) {
        return serviceAnswering(answers, List.of());
    }

    private ConversationService serviceAnswering(List<ChatModel.Answer> answers,
                                                 List<ToolSource> extraTools) {
        conversation = new ConversationService(plugin, (messages, tools, maxTokens) -> {
            asked.set(messages);
            offered.add(tools);
            budgets.add(maxTokens);
            int call = calls.getAndIncrement();
            return answers.get(Math.min(call, answers.size() - 1));
        }, memory, () -> NOW, extraTools);
        return conversation;
    }

    private Turn heard(String text) {
        return new Turn(NOW, "u1", "Victor", GUILD_ID, "My Server", CHANNEL_ID, "General", text);
    }

    /** Waits for the worker, which is where the model call and the speech happen. */
    private void waitForAnswer() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (asked.get() == null && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    @Test
    void nothingHappensUntilAConversationIsStarted() throws Exception {
        ConversationService service = serviceAnswering("bonjour");

        service.onTranscription(guild, heard("salut"));

        Thread.sleep(200);
        assertNull(asked.get());
        verifyNoInteractions(tts);
        assertFalse(service.isActive(guild));
    }

    @Test
    void startingAndStoppingReportWhetherAnythingChanged() {
        ConversationService service = serviceAnswering("ok");

        assertTrue(service.start(guild));
        assertTrue(service.isActive(guild));
        assertFalse(service.start(guild), "already answering");
        assertTrue(service.stop(guild));
        assertFalse(service.stop(guild), "was not answering");
    }

    @Test
    void anAnsweredSentenceIsSpokenAndRemembered() throws Exception {
        ConversationService service = serviceAnswering("il est six heures");
        service.start(guild);

        service.onTranscription(guild, heard("quelle heure il est ?"));
        waitForAnswer();

        verify(tts, timeout(5_000)).speak(same(guild), eq("il est six heures"), isNull());
        List<Turn> remembered = memory.channelHistory(GUILD_ID, CHANNEL_ID, 10);
        assertEquals(1, remembered.size(), "the answer is remembered; the question was remembered upstream");
        assertEquals(BOT_ID, remembered.get(0).userId(), "attributed to the bot, so the next prompt knows");
        assertEquals("Fluxcord", remembered.get(0).speaker());
        assertEquals("il est six heures", remembered.get(0).text());
    }

    @Test
    void theModelIsGivenTheQuestionAndThePersona() throws Exception {
        ConversationService service = serviceAnswering("ok");
        service.start(guild);

        service.onTranscription(guild, heard("dis quelque chose"));
        waitForAnswer();

        List<ChatModel.Message> messages = asked.get();
        assertNotNull(messages);
        assertEquals(ChatModel.Role.SYSTEM, messages.get(0).role());
        assertTrue(messages.get(0).content().contains("You are the assistant"));
        assertTrue(messages.get(messages.size() - 1).content().contains("dis quelque chose"));
    }

    @Test
    void aSilentModelIsNotSpokenAndNotRemembered() throws Exception {
        // The prompt tells the model to answer with an empty line when it has nothing to add.
        ConversationService service = serviceAnswering("   ");
        service.start(guild);

        service.onTranscription(guild, heard("bla bla"));
        waitForAnswer();

        Thread.sleep(200);
        verifyNoInteractions(tts);
        assertTrue(memory.channelHistory(GUILD_ID, CHANNEL_ID, 10).isEmpty());
    }

    @Test
    void withAWakeWordOnlyTheSentencesContainingItAreAnswered() throws Exception {
        // Answering everything said is the failure mode in a channel with more than two people.
        when(plugin.getSettings()).thenReturn(settings(true, "hé flux"));
        ConversationService service = serviceAnswering("oui ?");
        service.start(guild);

        service.onTranscription(guild, heard("on mange quoi ce soir"));
        Thread.sleep(200);
        assertNull(asked.get(), "not addressed to us");

        service.onTranscription(guild, heard("Hé Flux, on mange quoi ?"));
        waitForAnswer();

        assertNotNull(asked.get(), "the wake word is matched whatever the case");
        verify(tts, timeout(5_000)).speak(any(), eq("oui ?"), isNull());
    }

    @Test
    void answeringCanBeSwitchedOffInTheConfigurationEvenWhenStarted() throws Exception {
        when(plugin.getSettings()).thenReturn(settings(false, ""));
        ConversationService service = serviceAnswering("bonjour");
        service.start(guild);

        service.onTranscription(guild, heard("salut"));

        Thread.sleep(200);
        assertNull(asked.get());
    }

    @Test
    void anEmptySentenceIsNeverSentToTheModel() throws Exception {
        ConversationService service = serviceAnswering("ok");
        service.start(guild);

        service.onTranscription(guild, heard("   "));
        service.onTranscription(guild, heard(null));

        Thread.sleep(200);
        assertNull(asked.get());
    }

    @Test
    void nothingIsAskedWhenTheBotIsNoLongerInAChannel() throws Exception {
        // It could have been moved or disconnected between the sentence and its answer.
        when(audioManager.getConnectedChannel()).thenReturn(null);
        ConversationService service = serviceAnswering("ok");
        service.start(guild);

        service.onTranscription(guild, heard("salut"));

        Thread.sleep(200);
        assertNull(asked.get());
    }

    @Test
    void aModelFailureIsLoggedAndTheConversationKeepsGoing() throws Exception {
        // The worker must survive a provider error, or one rate limit ends the conversation.
        AtomicInteger attempts = new AtomicInteger();
        conversation = new ConversationService(plugin, (messages, tools, maxTokens) -> {
            if (attempts.incrementAndGet() == 1) {
                throw new AiRequestException("rate limited");
            }
            asked.set(messages);
            return ChatModel.Answer.spoken("deuxième essai");
        }, memory, () -> NOW);
        conversation.start(guild);

        conversation.onTranscription(guild, heard("premier"));
        Thread.sleep(200);
        conversation.onTranscription(guild, heard("second"));
        waitForAnswer();

        verify(tts, timeout(5_000)).speak(any(), eq("deuxième essai"), isNull());
    }

    @Test
    void aSpeechFailureDoesNotLoseTheAnswerFromTheMemory() throws Exception {
        // Remembered before spoken, so the next turn still sees what the bot said it would say.
        when(tts.speak(any(), anyString(), any()))
                .thenReturn(CompletableFuture.failedFuture(new AiRequestException("no voice")));
        ConversationService service = serviceAnswering("une réponse");
        service.start(guild);

        service.onTranscription(guild, heard("salut"));
        waitForAnswer();

        Thread.sleep(200);
        assertEquals(1, memory.channelHistory(GUILD_ID, CHANNEL_ID, 10).size());
    }

    @Test
    void theMoodOfTheChannelReachesTheModel() throws Exception {
        personaStore.nudgeMood(GUILD_ID, CHANNEL_ID, 0.9, 0.3, NOW);
        ConversationService service = serviceAnswering("ok");
        service.start(guild);

        service.onTranscription(guild, heard("salut"));
        waitForAnswer();

        assertTrue(asked.get().get(0).content().contains("enthusiastic"), asked.get().get(0).content());
    }

    @Test
    void whoIsPresentReachesTheModelAsContext() throws Exception {
        Member member = mock(Member.class);
        User user = mock(User.class);
        when(user.isBot()).thenReturn(false);
        when(member.getUser()).thenReturn(user);
        when(member.getId()).thenReturn("u2");
        when(member.getEffectiveName()).thenReturn("Alice");
        when(audioManager.getConnectedChannel().getMembers()).thenReturn(List.of(member));
        ConversationService service = serviceAnswering("ok");
        service.start(guild);

        service.onTranscription(guild, heard("salut"));
        waitForAnswer();

        assertTrue(asked.get().get(1).content().contains("Alice"), asked.get().get(1).content());
    }

    @Test
    void shuttingDownStopsAnsweringEverywhereAndIsSafeTwice() {
        ConversationService service = serviceAnswering("ok");
        service.start(guild);

        service.shutdown();

        assertFalse(service.isActive(guild));
        assertDoesNotThrow(service::shutdown);
    }

    // Memory as tool calls

    private static ChatModel.Answer asksFor(String tool, String arguments) {
        return new ChatModel.Answer("", null, List.of(new ChatModel.ToolCall("call_1", tool, arguments)));
    }

    /** Waits for the model to have been called {@code n} times. */
    private void waitForCalls(int n) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (calls.get() < n && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
    }

    @Test
    void noToolIsOfferedUnlessTheConfigurationAsksForIt() throws Exception {
        // A model that does not support them would refuse the request outright.
        ConversationService service = serviceAnswering("ok");
        service.start(guild);

        service.onTranscription(guild, heard("salut"));
        waitForAnswer();

        assertEquals(List.of(), offered.get(0));
    }

    @Test
    void aLookupIsRunAndItsResultGoesBackBeforeTheAnswer() throws Exception {
        when(plugin.getSettings()).thenReturn(settings(true, "", true, 3));
        memory.remember(new Turn(NOW - 60_000, "u1", "Victor", GUILD_ID, "My Server", CHANNEL_ID, "General",
                "on parlait de rhubarbe"));
        ConversationService service = serviceAnswering(List.of(
                asksFor(MemoryTools.RECALL_CHANNEL, "{\"limit\":5}"),
                ChatModel.Answer.spoken("de la rhubarbe, oui")));
        service.start(guild);

        service.onTranscription(guild, heard("on parlait de quoi ?"));
        waitForCalls(2);

        verify(tts, timeout(5_000)).speak(any(), eq("de la rhubarbe, oui"), isNull());
        List<ChatModel.Message> second = asked.get();
        ChatModel.Message replayed = second.get(second.size() - 2);
        assertEquals(ChatModel.Role.ASSISTANT, replayed.role());
        assertEquals("call_1", replayed.toolCalls().get(0).id());
        ChatModel.Message result = second.get(second.size() - 1);
        assertEquals(ChatModel.Role.TOOL, result.role());
        assertEquals("call_1", result.toolCallId());
        assertTrue(result.content().contains("rhubarbe"), result.content());
        assertFalse(offered.get(0).isEmpty(), "the tools were offered on the first round");
    }

    @Test
    void aModelThatKeepsAskingIsMadeToAnswerWithWhatItHas() throws Exception {
        // Otherwise one stubborn model holds the voice channel silent for as long as it likes.
        when(plugin.getSettings()).thenReturn(settings(true, "", true, 2));
        ConversationService service = serviceAnswering(List.of(
                asksFor(MemoryTools.RECALL_CHANNEL, "{}"),
                asksFor(MemoryTools.RECALL_SERVER, "{}"),
                ChatModel.Answer.spoken("bon, je ne sais pas")));
        service.start(guild);

        service.onTranscription(guild, heard("alors ?"));
        waitForCalls(3);

        verify(tts, timeout(5_000)).speak(any(), eq("bon, je ne sais pas"), isNull());
        assertEquals(3, calls.get(), "two rounds of tools, then the answer");
        assertFalse(offered.get(1).isEmpty());
        assertEquals(List.of(), offered.get(2), "on the last round the tools are withheld");
    }

    @Test
    void anUnknownToolIsAnsweredRatherThanEndingTheTurn() throws Exception {
        when(plugin.getSettings()).thenReturn(settings(true, "", true, 3));
        ConversationService service = serviceAnswering(List.of(
                asksFor("search_the_web", "{}"),
                ChatModel.Answer.spoken("je ne peux pas chercher")));
        service.start(guild);

        service.onTranscription(guild, heard("cherche ça"));
        waitForCalls(2);

        verify(tts, timeout(5_000)).speak(any(), eq("je ne peux pas chercher"), isNull());
        assertTrue(asked.get().get(asked.get().size() - 1).content().contains("no tool"));
    }

    // Speech to speech

    /** A recording of somebody talking, short enough to compare sample by sample. */
    private static PcmAudio aVoice() {
        return new PcmAudio(new byte[]{1, 0, 2, 0, 3, 0, 4, 0}, 16_000, 1);
    }

    private static ChatModel.Answer answeredOutLoud(String transcript, PcmAudio voice) {
        return new ChatModel.Answer(transcript, voice, List.of());
    }

    @Test
    void theRecordingReachesAModelThatCanHearIt() throws Exception {
        when(plugin.getSettings()).thenReturn(settings(true, "", false, 3,
                new ChatAudio(true, false, "alloy", "wav")));
        ConversationService service = serviceAnswering("ok");
        service.start(guild);

        service.onTranscription(guild, heard("salut"), aVoice());
        waitForAnswer();

        ChatModel.Message question = asked.get().get(asked.get().size() - 1);
        assertTrue(question.hasAudio(), "the model was told it can listen, so it gets the voice");
        assertEquals(aVoice(), question.audio());
        assertTrue(question.content().contains("salut"),
                "and the transcript stays: it carries who said it");
    }

    @Test
    void theRecordingIsWithheldFromAModelThatCannotHear() throws Exception {
        // Sending an input_audio part to a text-only model is how a working bot starts refusing every turn.
        ConversationService service = serviceAnswering("ok");
        service.start(guild);

        service.onTranscription(guild, heard("salut"), aVoice());
        waitForAnswer();

        assertFalse(asked.get().get(asked.get().size() - 1).hasAudio());
    }

    @Test
    void onlyTheSentenceBeingAnsweredCarriesItsRecording() throws Exception {
        // History as audio would grow the request by a megabyte a minute, and providers expire the audio.
        when(plugin.getSettings()).thenReturn(settings(true, "", false, 3,
                new ChatAudio(true, false, "alloy", "wav")));
        memory.remember(new Turn(NOW - 60_000, "u2", "Alice", GUILD_ID, "My Server", CHANNEL_ID,
                "General", "on parlait de rhubarbe"));
        ConversationService service = serviceAnswering("ok");
        service.start(guild);

        service.onTranscription(guild, heard("salut"), aVoice());
        waitForAnswer();

        List<ChatModel.Message> messages = asked.get();
        assertEquals(1, messages.stream().filter(ChatModel.Message::hasAudio).count(),
                "exactly one message carries audio, and it is the last");
        assertTrue(messages.get(messages.size() - 1).hasAudio());
    }

    @Test
    void aSpokenAnswerIsPlayedInsteadOfBeingSynthesised() throws Exception {
        when(plugin.getSettings()).thenReturn(settings(true, "", false, 3,
                new ChatAudio(true, true, "alloy", "wav")));
        PcmAudio voice = aVoice();
        conversation = serviceAnswering(List.of(answeredOutLoud("il est six heures", voice)));
        conversation.start(guild);

        conversation.onTranscription(guild, heard("quelle heure"), aVoice());

        verify(tts, timeout(5_000)).play(same(guild), eq(voice));
        verify(tts, never()).speak(any(), anyString(), any());
    }

    @Test
    void aSpokenAnswerIsRememberedByItsTranscript() throws Exception {
        when(plugin.getSettings()).thenReturn(settings(true, "", false, 3,
                new ChatAudio(true, true, "alloy", "wav")));
        conversation = serviceAnswering(List.of(answeredOutLoud("il est six heures", aVoice())));
        conversation.start(guild);

        conversation.onTranscription(guild, heard("quelle heure"), aVoice());
        verify(tts, timeout(5_000)).play(any(), any());

        assertTrue(memory.channelHistory(GUILD_ID, CHANNEL_ID, 10).stream()
                        .anyMatch(turn -> "il est six heures".equals(turn.text())),
                "the audio is played once, the words are what the next turn reads");
    }

    @Test
    void audioWithoutATranscriptIsStillPlayedButNotRemembered() throws Exception {
        // A placeholder in the memory would be quoted back later as something the bot really said.
        when(plugin.getSettings()).thenReturn(settings(true, "", false, 3,
                new ChatAudio(true, true, "alloy", "wav")));
        conversation = serviceAnswering(List.of(answeredOutLoud("", aVoice())));
        conversation.start(guild);

        conversation.onTranscription(guild, heard("quelle heure"), aVoice());

        verify(tts, timeout(5_000)).play(any(), any());
        assertTrue(memory.channelHistory(GUILD_ID, CHANNEL_ID, 10).stream()
                .noneMatch(turn -> BOT_ID.equals(turn.userId())));
    }

    @Test
    void aProviderThatIgnoresTheAudioRequestFallsBackToSynthesis() throws Exception {
        // Measured against Ollama 0.34: modalities is accepted and silently ignored - it answers in text with
        // no error. So asking for a voice must degrade to synthesising the text, not to silence.
        when(plugin.getSettings()).thenReturn(settings(true, "", false, 3,
                new ChatAudio(true, true, "alloy", "wav")));
        ConversationService service = serviceAnswering("il est six heures");
        service.start(guild);

        service.onTranscription(guild, heard("quelle heure"), aVoice());

        verify(tts, timeout(5_000)).speak(same(guild), eq("il est six heures"), isNull());
        verify(tts, never()).play(any(), any());
    }

    @Test
    void aModelThatSaysNothingInEitherFormStaysSilent() throws Exception {
        when(plugin.getSettings()).thenReturn(settings(true, "", false, 3,
                new ChatAudio(true, true, "alloy", "wav")));
        conversation = serviceAnswering(List.of(ChatModel.Answer.spoken("")));
        conversation.start(guild);

        conversation.onTranscription(guild, heard("salut"), aVoice());
        waitForCalls(1);

        verify(tts, never()).play(any(), any());
        verify(tts, never()).speak(any(), anyString(), any());
    }

    // More than one group of tools

    /** A group owning one tool, recording what it was asked to run. */
    private static final class FakeTools implements ToolSource {
        private final String name;
        private final List<String> ran = new CopyOnWriteArrayList<>();

        private FakeTools(String name) {
            this.name = name;
        }

        @Override
        public List<ChatModel.Tool> declarations() {
            return List.of(new ChatModel.Tool(name, "does " + name, java.util.Map.of()));
        }

        @Override
        public boolean handles(String called) {
            return name.equals(called);
        }

        @Override
        public String execute(ChatModel.ToolCall call, PersonaSnapshot snapshot, long nowMs) {
            ran.add(call.arguments());
            return "the answer from " + name;
        }
    }

    @Test
    void aSecondGroupOfToolsIsOfferedAlongsideTheMemory() throws Exception {
        when(plugin.getSettings()).thenReturn(settings(true, "", true, 3));
        FakeTools web = new FakeTools("search_the_web");
        ConversationService service = serviceAnswering(List.of(ChatModel.Answer.spoken("ok")), List.of(web));
        service.start(guild);

        service.onTranscription(guild, heard("salut"));
        waitForAnswer();

        List<String> names = offered.get(0).stream().map(ChatModel.Tool::name).toList();
        assertTrue(names.contains("search_the_web"), names.toString());
        assertTrue(names.contains(MemoryTools.RECALL_PERSON), names.toString());
    }

    @Test
    void aGroupThatIsNotTheMemoryIsOfferedEvenWhenMemoryToolsAreOff() throws Exception {
        // memory_tools is off because the fast model rarely calls one; a configured search backend is not an
        // accident, so it does not hide behind that switch.
        FakeTools web = new FakeTools("search_the_web");
        ConversationService service = serviceAnswering(List.of(ChatModel.Answer.spoken("ok")), List.of(web));
        service.start(guild);

        service.onTranscription(guild, heard("salut"));
        waitForAnswer();

        assertEquals(List.of("search_the_web"),
                offered.get(0).stream().map(ChatModel.Tool::name).toList());
    }

    @Test
    void aCallIsRunByTheGroupThatOwnsItAndNotByTheOther() throws Exception {
        when(plugin.getSettings()).thenReturn(settings(true, "", true, 3));
        memory.remember(new Turn(NOW - 1000, "u2", "Alice", GUILD_ID, "My Server", CHANNEL_ID,
                "General", "on parlait de rhubarbe"));
        FakeTools web = new FakeTools("search_the_web");
        ConversationService service = serviceAnswering(List.of(
                asksFor("search_the_web", "{\"query\":\"rhubarbe\"}"),
                ChatModel.Answer.spoken("la rhubarbe, donc")), List.of(web));
        service.start(guild);

        service.onTranscription(guild, heard("cherche rhubarbe"));
        waitForCalls(2);

        assertEquals(List.of("{\"query\":\"rhubarbe\"}"), web.ran, "the search group ran it");
        ChatModel.Message result = asked.get().get(asked.get().size() - 1);
        assertEquals(ChatModel.Role.TOOL, result.role());
        assertEquals("the answer from search_the_web", result.content());
    }

    @Test
    void aToolNoGroupOwnsIsAnsweredRatherThanEndingTheTurn() throws Exception {
        when(plugin.getSettings()).thenReturn(settings(true, "", true, 3));
        ConversationService service = serviceAnswering(List.of(
                asksFor("order_a_pizza", "{}"),
                ChatModel.Answer.spoken("je ne peux pas faire ça")));
        service.start(guild);

        service.onTranscription(guild, heard("commande une pizza"));
        waitForCalls(2);

        assertTrue(asked.get().get(asked.get().size() - 1).content().contains("no tool called order_a_pizza"),
                asked.get().get(asked.get().size() - 1).content());
    }

    @Test
    void aRoundThatOffersToolsGetsARoomierBudgetThanTheOneThatAnswers() throws Exception {
        // Measured: with the 120 of max_reply_tokens, Gemma 4 E4B spent exactly 120 completion tokens
        // thinking on a tool round and returned no call and empty content - silence in the channel.
        // One round of tools, so the second one is the answering round and offers none.
        when(plugin.getSettings()).thenReturn(settings(true, "", true, 1));
        ConversationService service = serviceAnswering(List.of(
                asksFor(MemoryTools.RECALL_CHANNEL, "{}"),
                ChatModel.Answer.spoken("voilà")));
        service.start(guild);

        service.onTranscription(guild, heard("salut"));
        waitForCalls(2);

        assertEquals(TOOL_TOKENS, budgets.get(0), "the round that may call something can think first");
        assertTrue(offered.get(0).size() > 0, "and it really was offered them");
        assertEquals(120, budgets.get(1), "the round that only answers keeps the short budget");
        assertTrue(offered.get(1).isEmpty(), "because it is offered nothing");
    }

    /** The plugin's language adapter, which is only reached when something has to be reported to a human. */
    private void stubLanguage(String answer) {
        PluginLanguageAdapter language = mock(PluginLanguageAdapter.class);
        when(language.getString(anyString(), any())).thenReturn(answer);
        when(plugin.getLanguage()).thenReturn(language);
    }

    // The mood the model reports

    @Test
    void theRoomIsReadAfterTheAnswerAndMovesTheMood() throws Exception {
        when(plugin.getSettings()).thenReturn(settingsReadingTheMood());
        // One scripted answer for the spoken turn, one for the mood reading that follows it.
        ConversationService service = serviceAnswering(List.of(
                ChatModel.Answer.spoken("ah mince"),
                ChatModel.Answer.spoken("{\"energy\": -0.8, \"warmth\": 0.6}")));
        service.start(guild);

        service.onTranscription(guild, heard("mon chat est mort hier"));
        waitForCalls(2);

        Mood mood = personaStore.mood(GUILD_ID, CHANNEL_ID, NOW);
        assertEquals(-0.8, mood.energy(), 1e-6, "the room was read as sad, so the energy went down");
        assertEquals(0.6, mood.warmth(), 1e-6);
    }

    @Test
    void theAnswerIsSpokenBeforeTheRoomIsRead() throws Exception {
        // Nobody should wait a third of a second on a mood reading to hear the reply.
        when(plugin.getSettings()).thenReturn(settingsReadingTheMood());
        ConversationService service = serviceAnswering(List.of(
                ChatModel.Answer.spoken("voilà"),
                ChatModel.Answer.spoken("{\"energy\": 0.5, \"warmth\": 0.5}")));
        service.start(guild);

        service.onTranscription(guild, heard("salut"));

        verify(tts, timeout(5_000)).speak(same(guild), eq("voilà"), isNull());
        waitForCalls(2);
    }

    @Test
    void aMoodReadingThatMakesNoSenseLeavesTheMoodWhereItWas() throws Exception {
        when(plugin.getSettings()).thenReturn(settingsReadingTheMood());
        ConversationService service = serviceAnswering(List.of(
                ChatModel.Answer.spoken("voilà"),
                ChatModel.Answer.spoken("je ne sais pas trop")));
        service.start(guild);

        service.onTranscription(guild, heard("salut"));
        waitForCalls(2);

        assertTrue(personaStore.mood(GUILD_ID, CHANNEL_ID, NOW).isNeutral());
    }

    @Test
    void nothingIsAskedAboutTheRoomWhenTheConfigurationSaysNotTo() throws Exception {
        ConversationService service = serviceAnswering("ok");
        service.start(guild);

        service.onTranscription(guild, heard("salut"));
        waitForAnswer();
        Thread.sleep(200);

        assertEquals(1, calls.get(), "one turn, one request");
    }

    @Test
    void beingUnableToSpeakIsSaidInTheChannelOnceAndNotOncePerSentence() throws Exception {
        // Otherwise the only symptom is silence, and the reason is in a log nobody is reading.
        MessageChannel output = mock(MessageChannel.class, RETURNS_DEEP_STUBS);
        stubLanguage("I have an answer but no voice");
        when(tts.speak(any(), anyString(), any())).thenReturn(
                CompletableFuture.failedFuture(new AiRequestException("no speech server")));
        ConversationService service = serviceAnswering("bonjour");
        service.start(guild, output);

        service.onTranscription(guild, heard("salut"));
        waitForAnswer();
        service.onTranscription(guild, heard("tu es là ?"));
        waitForCalls(2);
        Thread.sleep(200);

        verify(output, times(1)).sendMessageEmbeds(any(MessageEmbed.class));
    }

    @Test
    void aFreshStartIsWillingToComplainAgain() throws Exception {
        MessageChannel output = mock(MessageChannel.class, RETURNS_DEEP_STUBS);
        stubLanguage("no voice");
        when(tts.speak(any(), anyString(), any())).thenReturn(
                CompletableFuture.failedFuture(new AiRequestException("no speech server")));
        ConversationService service = serviceAnswering("bonjour");

        service.start(guild, output);
        service.onTranscription(guild, heard("salut"));
        waitForAnswer();
        Thread.sleep(200);
        service.stop(guild);
        service.start(guild, output);
        service.onTranscription(guild, heard("et maintenant ?"));
        waitForCalls(2);
        Thread.sleep(200);

        verify(output, times(2)).sendMessageEmbeds(any(MessageEmbed.class));
    }

    /** Seen in production, 2026-12-20: fifteen sentences without an answer, and nothing in the log to say why. */
    @Test
    void aSentenceThatDoesNotWakeTheBotLeavesATraceWithoutItsWords() {
        when(plugin.botNames(any())).thenReturn(List.of("Marvin"));
        AiSettings named = settings(true, "Marvin");
        when(plugin.getSettings()).thenReturn(named);
        ConversationService service = serviceAnswering("ok");
        service.start(guild);
        var log = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("conversation-test");
        var lines = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
        ch.qos.logback.classic.Level before = log.getLevel();
        lines.start();
        log.addAppender(lines);
        log.setLevel(ch.qos.logback.classic.Level.INFO);
        try {
            service.onTranscription(guild, heard("on mange une pizza"), new PcmAudio(new byte[192_000], 48_000, 2));
            service.onTranscription(guild, heard("Fluxcord, une pizza"));
            service.onTranscription(guild, heard("Martin, une pizza"));
        } finally {
            log.detachAppender(lines);
            log.setLevel(before);
        }

        List<String> traces = lines.list.stream().map(line -> line.getFormattedMessage()
                + line.getKeyValuePairs()).toList();
        assertEquals(3, traces.size(), traces.toString());
        assertTrue(traces.get(0).contains("name_not_heard") && traces.get(0).contains("1000"), traces.get(0));
        assertTrue(traces.get(1).contains("persona_name_does_not_wake"), traces.get(1));
        assertTrue(traces.get(2).contains("name_almost_heard"), traces.get(2));
        assertTrue(traces.stream().noneMatch(line -> line.contains("pizza")), traces.toString());
        assertNull(asked.get());
    }

    /** What the configuration holds, as the core reads it: a list is a list, a scalar only a string. */
    private static AiSettings.ChatSettings configured(List<String> list, String scalar) {
        var config = mock(fr.farmvivi.fluxcord.api.config.Configuration.class, call -> switch (call.getMethod().getName()) {
            case "getStringList" -> "conversation.wake_word".equals(call.getArgument(0)) && list != null
                    ? list : call.getArgument(1);
            case "getString" -> "conversation.wake_word".equals(call.getArgument(0)) ? scalar : call.getArgument(1);
            default -> call.getArguments().length > 1 ? call.getArgument(1) : null;
        });
        return AiSettings.from(config, LoggerFactory.getLogger("settings-test")).chat();
    }

    @Test
    void severalWakeWordsMayBeGivenAndASingleOneStillWorks() {
        AiSettings.ChatSettings several = configured(List.of("Fluxcord", " Jarvis ", ""), "[Fluxcord, Jarvis]");

        assertEquals(List.of("Fluxcord", "Jarvis"), several.wakeWords());
        for (String name : List.of("Fluxcord", "Jarvis", "Marvin")) {
            assertTrue(several.isAddressedToUs(name + ", tu m'entends ?", List.of("Marvin")), name);
        }
        assertFalse(several.isAddressedToUs("tu m'entends ?", List.of("Marvin")));
        assertEquals(List.of("hé flux"), configured(null, "hé flux").wakeWords());
        assertEquals(List.of(), configured(null, "").wakeWords(), "what production has today");
        assertEquals(List.of(), configured(List.of(), "[]").wakeWords());
    }

    /** How one bot can be given the persona name back: the setting, not a new default. */
    @Test
    void theWakeWordWakesTheBotOnTopOfTheNameShownInTheServer() {
        AiSettings.ChatSettings chat = settings(true, "Fluxcord").chat();

        assertTrue(chat.isAddressedToUs("Fluxcord, tu m'entends ?", List.of("Marvin")));
        assertTrue(chat.isAddressedToUs("Marvin, tu m'entends ?", List.of("Marvin")));
        assertFalse(chat.isAddressedToUs("tu m'entends ?", List.of("Marvin")));
    }
}
