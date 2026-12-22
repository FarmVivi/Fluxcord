package fr.farmvivi.fluxcord.plugins.aiaudio.realtime;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import fr.farmvivi.fluxcord.api.audio.PcmAudio;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.ChatModel;
import fr.farmvivi.fluxcord.plugins.aiaudio.conversation.ToolSource;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.ConversationContext;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.Mood;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.Persona;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.PersonaSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * What a full-duplex conversation does with each event.
 *
 * <p>The socket is replaced by a recording {@link RealtimeLink}, so everything that matters is observable:
 * whether the bot shuts up when somebody talks over it, whether a tool result goes back with the right id,
 * whether a turn is attributed to the person who actually said it, and whether a broken connection is reported
 * once. What this cannot show is that the services send these events under these names: the frames are
 * {@link RealtimeProtocolTest}'s subject, and the names were confirmed by running both services (see the README).
 */
class RealtimeConversationTest {

    private static final long NOW = 2_000_000L;

    /** Everything the conversation sent, in order. */
    private final List<String> sent = new ArrayList<>();
    private final List<PcmAudio> played = new ArrayList<>();
    private final List<Turn> remembered = new ArrayList<>();
    private final List<String> reported = new ArrayList<>();
    private final AtomicInteger stops = new AtomicInteger();
    private final AtomicInteger closes = new AtomicInteger();

    private RealtimeConversation conversation;
    private Consumer<RealtimeProtocol.Event> events;

    /** A link that records frames and stays open until closed. */
    private final class RecordingLink implements RealtimeLink {
        private boolean open = true;

        @Override
        public void send(String frame) {
            sent.add(frame);
        }

        @Override
        public void close() {
            open = false;
            closes.incrementAndGet();
        }

        @Override
        public boolean isOpen() {
            return open;
        }
    }

    private static PersonaSnapshot snapshot() {
        ConversationContext conversation = new ConversationContext("g1", "My Server", "c1", "General",
                List.of(), List.of(), List.of());
        return new PersonaSnapshot(new Persona("Fluxcord", List.of(), "neutre", Locale.FRANCE, ""),
                Mood.neutral(NOW), conversation,
                List.of(new PersonaSnapshot.Acquaintance("u1", "Victor",
                        PersonaSnapshot.Acquaintance.Level.REGULAR, 10)));
    }

    /** A tool group that records what it ran. */
    private final List<String> ran = new ArrayList<>();

    private final ToolSource tools = new ToolSource() {
        @Override
        public List<ChatModel.Tool> declarations() {
            return List.of(new ChatModel.Tool("search_the_web", "Search the web", Map.of()));
        }

        @Override
        public boolean handles(String name) {
            return "search_the_web".equals(name);
        }

        @Override
        public String execute(ChatModel.ToolCall call, PersonaSnapshot snapshot, long nowMs) {
            ran.add(call.name() + " " + call.arguments());
            return "it says Spain won";
        }
    };

    @BeforeEach
    void setUp() {
        conversation = new RealtimeConversation(
                LoggerFactory.getLogger(RealtimeConversationTest.class), new OpenAiRealtime(),
                () -> NOW, List.of(tools),
                played::add, stops::incrementAndGet, remembered::add, reported::add);
        conversation.start(snapshot(), "You are Fluxcord.", "marin", "bot-1", sink -> {
            events = sink;
            return new RecordingLink();
        });
        sent.clear();
    }

    private static JsonObject frame(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    private List<String> types() {
        return sent.stream().map(f -> frame(f).get("type").getAsString()).toList();
    }

    private static PcmAudio audio(int bytes) {
        return new PcmAudio(new byte[bytes], OpenAiRealtime.SAMPLE_RATE, 1);
    }

    private static String audioDelta(PcmAudio audio) {
        return "{\"type\":\"response.output_audio.delta\",\"delta\":\""
                + Base64.getEncoder().encodeToString(audio.samples()) + "\"}";
    }

    @Test
    void openingTheConversationDeclaresThePersonaAndTheTools() {
        // setUp cleared the list, so reopen to look at the opening frame.
        sent.clear();
        conversation.start(snapshot(), "You are Fluxcord.", "marin", "bot-1",
                sink -> new RecordingLink());

        JsonObject session = frame(sent.get(0)).getAsJsonObject("session");
        assertEquals("session.update", frame(sent.get(0)).get("type").getAsString());
        assertEquals("You are Fluxcord.", session.get("instructions").getAsString());
        assertEquals("search_the_web",
                session.getAsJsonArray("tools").get(0).getAsJsonObject().get("name").getAsString());
    }

    @Test
    void openingAlsoSendsWhereItIsAndWhatItIsCalledThere() {
        // The defect this pins: the system message points at the context for the bot's own name - a server
        // nickname is untrusted text and must stay out of the instructions - and this path sent no context
        // at all. The bot therefore answered to the name in the configuration file, telling people "I am
        // Fluxcord" in a server where its Discord account is called something else entirely.
        // setUp cleared the list, so reopen to look at the opening frames.
        sent.clear();
        conversation.start(snapshot(), "You are Fluxcord.", "marin", "bot-1",
                sink -> new RecordingLink());

        String context = sent.stream()
                .filter(frame -> frame.contains("conversation.item.create"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("no user content was sent: " + sent));

        assertTrue(context.contains("General"), "the channel it is in: " + context);
        assertTrue(context.contains("My Server"), "the server it is on: " + context);
    }

    @Test
    void theFirstChunkFromSomebodyNamesThemAndLaterChunksDoNot() {
        conversation.hear("u1", "Victor", audio(480));
        conversation.hear("u1", "Victor", audio(480));

        assertEquals(List.of("conversation.item.create", "input_audio_buffer.append",
                "input_audio_buffer.append"), types(),
                "named once, then just audio: " + types());
    }

    @Test
    void theSpeakerIsNamedAgainWhenSomebodyElseTakesOver() {
        // The single input buffer is the one thing that would lose attribution; this is what keeps it.
        conversation.hear("u1", "Victor", audio(480));
        conversation.hear("u2", "Alice", audio(480));
        conversation.hear("u1", "Victor", audio(480));

        assertEquals(3, types().stream().filter("conversation.item.create"::equals).count(),
                "once per change of speaker: " + types());
    }

    @Test
    void audioFromTheServiceIsPlayed() {
        PcmAudio voice = audio(960);

        events.accept(new OpenAiRealtime().parse(audioDelta(voice)));

        assertEquals(List.of(voice), played);
    }

    @Test
    void somebodyTalkingOverTheBotStopsItOnBothSides() {
        // Cancelling without clearing would leave the bot finishing a sentence the service has abandoned.
        events.accept(new OpenAiRealtime().parse(audioDelta(audio(960))));

        events.accept(new OpenAiRealtime().parse("{\"type\":\"input_audio_buffer.speech_started\"}"));

        assertTrue(types().contains("response.cancel"), types().toString());
        assertEquals(1, stops.get(), "and what was queued here is dropped");
    }

    @Test
    void whatTheBotSaidIsRememberedByItsWordsWhenTheAnswerEnds() {
        events.accept(new OpenAiRealtime().parse(
                "{\"type\":\"response.output_audio_transcript.delta\",\"delta\":\"il est \"}"));
        events.accept(new OpenAiRealtime().parse(
                "{\"type\":\"response.output_audio_transcript.delta\",\"delta\":\"six heures\"}"));

        events.accept(new OpenAiRealtime().parse("{\"type\":\"response.done\"}"));

        assertEquals(1, remembered.size());
        assertEquals("il est six heures", remembered.get(0).text(), "the deltas are one sentence");
        assertEquals("bot-1", remembered.get(0).userId(), "attributed to the bot");
        assertEquals("Fluxcord", remembered.get(0).speaker());
    }

    @Test
    void anInterruptedAnswerKeepsWhatWasActuallySaid() {
        events.accept(new OpenAiRealtime().parse(
                "{\"type\":\"response.output_audio_transcript.delta\",\"delta\":\"alors en fait\"}"));

        events.accept(new OpenAiRealtime().parse("{\"type\":\"input_audio_buffer.speech_started\"}"));

        assertEquals(1, remembered.size(), "cut off, but it did say that much");
        assertEquals("alors en fait", remembered.get(0).text());
    }

    @Test
    void anAnswerWithNoWordsInItIsNotRemembered() {
        events.accept(new OpenAiRealtime().parse("{\"type\":\"response.done\"}"));

        assertTrue(remembered.isEmpty());
    }

    @Test
    void whatSomebodySaidIsAttributedToWhoeverWasSpeaking() {
        conversation.hear("u1", "Victor", audio(480));

        events.accept(new OpenAiRealtime().parse(
                "{\"type\":\"conversation.item.input_audio_transcription.completed\","
                        + "\"transcript\":\"quelle heure il est ?\"}"));

        assertEquals(1, remembered.size());
        assertEquals("u1", remembered.get(0).userId());
        assertEquals("Victor", remembered.get(0).speaker(),
                "the name the context showed, so the memory reads the same either way");
        assertEquals("quelle heure il est ?", remembered.get(0).text());
    }

    /**
     * What the service writes instead of words, and what it cost. MEASURED 2026-11-07: the literal
     * {@code <noise>} came back three times in 40 seconds on an empty channel, each one remembered as a turn
     * and each one resetting the idle window - about 49 seconds of a paid session bought with nothing said.
     */
    @Test
    void theServicesOwnMarkerIsNotSomethingSomebodySaid() {
        conversation.hear("u1", "Victor", audio(480));
        long before = conversation.lastActivityMs();

        events.accept(new OpenAiRealtime().parse(
                "{\"type\":\"conversation.item.input_audio_transcription.completed\","
                        + "\"transcript\":\"<noise>\"}"));

        assertTrue(remembered.isEmpty(), "nothing was said, so there is nothing to remember");
        assertEquals(before, conversation.lastActivityMs(),
                "and above all the idle window must still be able to elapse - that is what was being paid for");
    }

    @Test
    void aMarkerGluedToRealSpeechIsStrippedRatherThanThrownAway() {
        // One of the three measured lines arrived as exactly this shape. Dropping it loses the sentence;
        // keeping it whole remembers the bot as having heard the word "noise".
        conversation.hear("u1", "Victor", audio(480));

        events.accept(new OpenAiRealtime().parse(
                "{\"type\":\"conversation.item.input_audio_transcription.completed\","
                        + "\"transcript\":\"<noise> du coup la playlist\"}"));

        assertEquals(1, remembered.size());
        assertEquals("du coup la playlist", remembered.get(0).text());
    }

    @Test
    void punctuationOnItsOwnIsNotSpeechEither() {
        conversation.hear("u1", "Victor", audio(480));

        events.accept(new OpenAiRealtime().parse(
                "{\"type\":\"conversation.item.input_audio_transcription.completed\","
                        + "\"transcript\":\" ... \"}"));

        assertTrue(remembered.isEmpty());
    }

    @Test
    void aSquareBracketedMarkerCountsAsOneToo() {
        conversation.hear("u1", "Victor", audio(480));

        events.accept(new OpenAiRealtime().parse(
                "{\"type\":\"conversation.item.input_audio_transcription.completed\","
                        + "\"transcript\":\"[BLANK_AUDIO]\"}"));

        assertTrue(remembered.isEmpty());
    }

    @Test
    void aSentenceThatMerelyContainsAngleBracketsIsStillASentence() {
        // The pattern is bounded and must not eat a real sentence that happens to use the characters.
        conversation.hear("u1", "Victor", audio(480));

        events.accept(new OpenAiRealtime().parse(
                "{\"type\":\"conversation.item.input_audio_transcription.completed\","
                        + "\"transcript\":\"est-ce que 3 < 5 ou pas\"}"));

        assertEquals(1, remembered.size());
        assertEquals("est-ce que 3 < 5 ou pas", remembered.get(0).text());
    }

    /**
     * The model hanging up when the conversation is over, which is what the engage window alone could never
     * do: it elapses after the last thing said, so every exchange was followed by thirty seconds of a paid
     * full-duplex connection listening to a room that had finished with it.
     */
    @org.junit.jupiter.api.Nested
    class EndingTheConversation {

        @Test
        void askingToEndDoesNotEndItWhileThereIsStillSomethingToSay() {
            // The tool phase runs before the model speaks: the frames carrying "de rien, a plus" have not
            // been sent yet, so closing where the tool runs cuts the goodbye off mid-word.
            conversation.endAfterSpeaking("the model said so");

            assertTrue(conversation.isOpen(), "still open, because nothing has been said yet");
            assertEquals(0, closes.get());
        }

        @Test
        void theSessionClosesOnceTheAnswerIsDone() {
            conversation.endAfterSpeaking("the model said so");

            events.accept(new OpenAiRealtime().parse(
                    "{\"type\":\"response.output_audio_transcript.delta\",\"delta\":\"de rien, a plus\"}"));
            events.accept(new OpenAiRealtime().parse("{\"type\":\"response.done\"}"));

            assertFalse(conversation.isOpen());
            assertEquals(1, closes.get());
        }

        @Test
        void itDoesNotHangUpWhenTheAnswerItJustGaveAsksAQuestion() {
            // MEASURED 2026-11-07, twice in ninety seconds, and the reason the prompt rule alone was the
            // wrong answer: the model called the tool and the answer from the same response was
            // "Pourrais-tu me donner les noms des artistes ?". It hung up having just asked for something;
            // Victor answered into a closed session, and because re-waking needs the name again and the
            // transcriber writes "Chris" as "crise", he could not get the bot back at all.
            //
            // The tool phase runs BEFORE the reply is composed, so no instruction can make the model apply
            // a rule about words it has not written yet. The words are in hand here.
            conversation.endAfterSpeaking("the model said so");

            events.accept(new OpenAiRealtime().parse(
                    "{\"type\":\"response.output_audio_transcript.delta\","
                            + "\"delta\":\"Pourrais-tu me donner les noms des artistes ?\"}"));
            events.accept(new OpenAiRealtime().parse("{\"type\":\"response.done\"}"));

            assertTrue(conversation.isOpen(), "a bot that has just asked something has to hear the answer");
            assertEquals(0, closes.get());
        }

        @Test
        void theRequestIsDroppedRatherThanDeferredToTheNextAnswer() {
            // Not merely postponed: the conversation is not over, and if the model still wants to end it
            // once it has what it asked for, it can say so again. Deferring would hang up on the very
            // sentence that answered the question.
            conversation.endAfterSpeaking("the model said so");
            events.accept(new OpenAiRealtime().parse(
                    "{\"type\":\"response.output_audio_transcript.delta\",\"delta\":\"laquelle des deux ?\"}"));
            events.accept(new OpenAiRealtime().parse("{\"type\":\"response.done\"}"));

            events.accept(new OpenAiRealtime().parse(
                    "{\"type\":\"response.output_audio_transcript.delta\",\"delta\":\"c'est fait\"}"));
            events.accept(new OpenAiRealtime().parse("{\"type\":\"response.done\"}"));

            assertTrue(conversation.isOpen(), "the second answer must not inherit the cancelled request");
            assertEquals(0, closes.get());
        }

        @Test
        void aQuestionMarkInsideTheSentenceIsNotAQuestionAtTheEnd() {
            conversation.endAfterSpeaking("the model said so");

            events.accept(new OpenAiRealtime().parse(
                    "{\"type\":\"response.output_audio_transcript.delta\","
                            + "\"delta\":\"Tu demandais laquelle ? C'est celle de Bowie. Bonne soiree.\"}"));
            events.accept(new OpenAiRealtime().parse("{\"type\":\"response.done\"}"));

            assertFalse(conversation.isOpen(), "it answered the question rather than asking one");
            assertEquals(1, closes.get());
        }

        @Test
        void punctuationAfterTheQuestionMarkStillCounts() {
            // A transcript closes a quote after the mark, and French puts a space before it.
            conversation.endAfterSpeaking("the model said so");

            events.accept(new OpenAiRealtime().parse(
                    "{\"type\":\"response.output_audio_transcript.delta\",\"delta\":\"laquelle veux-tu ? \"}"));
            events.accept(new OpenAiRealtime().parse("{\"type\":\"response.done\"}"));

            assertTrue(conversation.isOpen());
        }

        @Test
        void anAnswerWithNoWordsAtAllIsNotAQuestionAndStillEndsTheSession() {
            // A response that said nothing has asked nothing, so the hang-up stands.
            conversation.endAfterSpeaking("the model said so");

            events.accept(new OpenAiRealtime().parse("{\"type\":\"response.done\"}"));

            assertFalse(conversation.isOpen());
            assertEquals(1, closes.get());
        }

        @Test
        void theGoodbyeIsStillRememberedAsSomethingTheBotSaid() {
            // Closing the link does not stop what is already queued for playback, and the words have to
            // survive too - a conversation that ends is still a conversation that happened.
            conversation.endAfterSpeaking("the model said so");

            events.accept(new OpenAiRealtime().parse(
                    "{\"type\":\"response.output_audio_transcript.delta\",\"delta\":\"de rien, a plus\"}"));
            events.accept(new OpenAiRealtime().parse("{\"type\":\"response.done\"}"));

            assertEquals(1, remembered.size());
            assertEquals("de rien, a plus", remembered.get(0).text());
            assertEquals("bot-1", remembered.get(0).userId());
        }

        @Test
        void anAnswerNobodyAskedToEndLeavesTheSessionOpen() {
            events.accept(new OpenAiRealtime().parse(
                    "{\"type\":\"response.output_audio_transcript.delta\",\"delta\":\"il est six heures\"}"));
            events.accept(new OpenAiRealtime().parse("{\"type\":\"response.done\"}"));

            assertTrue(conversation.isOpen());
            assertEquals(0, closes.get());
        }

        @Test
        void theSessionIsNotCloseTwiceWhenTheServiceAlsoHangsUp() {
            conversation.endAfterSpeaking("the model said so");
            events.accept(new OpenAiRealtime().parse("{\"type\":\"response.done\"}"));
            assertEquals(1, closes.get());

            events.accept(new OpenAiRealtime().parse("{\"type\":\"response.done\"}"));

            assertEquals(1, closes.get(), "letGo is guarded, and a second response cannot reopen anything");
        }
    }

    @Test
    void aToolIsRunAndItsResultGoesBackWithTheIdTheModelUsed() {
        events.accept(new OpenAiRealtime().parse(
                "{\"type\":\"response.function_call_arguments.done\",\"call_id\":\"call_9\","
                        + "\"name\":\"search_the_web\",\"arguments\":\"{}\"}"));

        assertEquals(List.of("search_the_web {}"), ran);
        JsonObject result = frame(sent.get(sent.size() - 2)).getAsJsonObject("item");
        assertEquals("function_call_output", result.get("type").getAsString());
        assertEquals("call_9", result.get("call_id").getAsString());
        assertEquals("it says Spain won", result.get("output").getAsString());
        assertEquals("response.create", frame(sent.get(sent.size() - 1)).get("type").getAsString(),
                "and the answer is asked to continue");
    }

    @Test
    void everyCallOfABatchIsRunBeforeTheAnswerIsAskedToContinue() {
        // The defect this pins: the batch used to be answered one call at a time, each followed by its own
        // request to continue, so the model spoke after the first result and the rest were never acted on.
        // "Add me ten tracks" added two. Every call runs first; continuing is asked for once, at the end.
        events.accept(new RealtimeProtocol.Event.ToolCalled(List.of(
                new ChatModel.ToolCall("a", "search_the_web", "{\"q\":1}"),
                new ChatModel.ToolCall("b", "search_the_web", "{\"q\":2}"),
                new ChatModel.ToolCall("c", "search_the_web", "{\"q\":3}"))));

        assertEquals(List.of("search_the_web {\"q\":1}", "search_the_web {\"q\":2}",
                "search_the_web {\"q\":3}"), ran, "all of them, in order");
        assertEquals(1, types().stream().filter("response.create"::equals).count(),
                "asked to continue once, not once per call");
        assertEquals("response.create", types().get(types().size() - 1), "and only after the last result");
    }

    @Test
    void aToolNobodyOwnsIsAnsweredRatherThanLeavingTheModelWaiting() {
        events.accept(new OpenAiRealtime().parse(
                "{\"type\":\"response.function_call_arguments.done\",\"call_id\":\"c\","
                        + "\"name\":\"order_a_pizza\",\"arguments\":\"{}\"}"));

        assertTrue(ran.isEmpty());
        assertTrue(frame(sent.get(sent.size() - 2)).getAsJsonObject("item").get("output").getAsString()
                .contains("no tool called order_a_pizza"));
    }

    @Test
    void aBrokenConnectionIsReportedOnceAndClosed() {
        events.accept(new OpenAiRealtime().parse("{\"type\":\"error\",\"error\":{\"message\":\"quota gone\"}}"));
        events.accept(new OpenAiRealtime().parse("{\"type\":\"error\",\"error\":{\"message\":\"again\"}}"));

        assertEquals(List.of("quota gone"), reported, "once, not once a frame");
        assertEquals(1, closes.get());
        assertFalse(conversation.isOpen());
    }

    @Test
    void nothingIsSentOnceTheConversationIsClosed() {
        conversation.close();
        sent.clear();

        conversation.hear("u1", "Victor", audio(480));

        assertTrue(sent.isEmpty());
    }

    @Test
    void closingTwiceIsHarmlessAndSoIsClosingOneThatNeverOpened() {
        assertDoesNotThrow(() -> {
            conversation.close();
            conversation.close();
            new RealtimeConversation(LoggerFactory.getLogger("x"), new OpenAiRealtime(), () -> NOW, List.of(),
                    played::add, stops::incrementAndGet, remembered::add, reported::add).close();
        });
    }

    @Test
    void silenceIsNotSent() {
        conversation.hear("u1", "Victor", null);
        conversation.hear("u1", "Victor", new PcmAudio(new byte[0], OpenAiRealtime.SAMPLE_RATE, 1));

        assertTrue(sent.isEmpty());
    }
}
