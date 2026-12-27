package fr.farmvivi.fluxcord.plugins.aiaudio.realtime;

import fr.farmvivi.fluxcord.api.audio.PcmAudio;
import fr.farmvivi.fluxcord.plugins.aiaudio.conversation.Address;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.ConversationContext;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.Mood;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.Persona;
import fr.farmvivi.fluxcord.plugins.aiaudio.persona.PersonaSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A voice channel with eight people in it: who closes a turn, and which turns deserve an answer.
 *
 * <p>Left to the service, a full-duplex session answers every single utterance and lets anybody with a
 * microphone cut the bot off mid-sentence. That is pleasant with one person in the channel and unusable with
 * eight — the bot talks constantly and finishes nothing. These tests pin the other arrangement: the plugin
 * closes turns on silence, the bot hears and remembers everything, and it only speaks when somebody said its
 * name.
 *
 * <p>The clock is mutable here, unlike in {@link RealtimeConversationTest}, because silence is the thing
 * being tested and silence is measured in time passing.
 */
class RealtimeTurnTakingTest {

    private static final long START = 1_000_000L;
    private static final long SILENCE_MS = 1_200;

    private final AtomicLong now = new AtomicLong(START);
    private final List<String> sent = new ArrayList<>();
    private final List<PcmAudio> played = new ArrayList<>();
    private final List<Turn> remembered = new ArrayList<>();
    private final AtomicInteger stops = new AtomicInteger();

    private final List<RealtimeProtocol.Event.Usage> billed = new ArrayList<>();
    private final List<String> billedTo = new ArrayList<>();
    private int opened;
    private boolean canOpen = true;
    private final java.util.Set<Integer> closed = new java.util.HashSet<>();

    private RealtimeConversation conversation;
    private Consumer<RealtimeProtocol.Event> events;

    /** Opens a conversation in which this plugin closes turns and the bot wakes on its name. */
    private void open(RealtimeProtocol protocol) {
        conversation = new RealtimeConversation(
                LoggerFactory.getLogger(RealtimeTurnTakingTest.class), protocol, now::get, List.of(),
                played::add, stops::incrementAndGet, remembered::add, message -> { },
                false, SILENCE_MS, spoken -> Address.addressed(spoken, List.of("Fluxcord")));
        conversation.start(snapshot(), "You are Fluxcord.", "marin", "bot-1", sink -> {
            events = sink;
            // Honest about being closed: a double that always answers "open" hides every bug about
            // letting go of a session.
            return new RealtimeLink() {
                private boolean open = true;

                @Override
                public void send(String frame) {
                    sent.add(frame);
                }

                @Override
                public void close() {
                    open = false;
                }

                @Override
                public boolean isOpen() {
                    return open;
                }
            };
        }, List.of("Fluxcord"));
        events.accept(new RealtimeProtocol.Event.Ready());
        sent.clear();
    }

    @BeforeEach
    void setUp() {
        open(new OpenAiRealtime());
    }

    private static PersonaSnapshot snapshot() {
        ConversationContext context = new ConversationContext("g1", "My Server", "c1", "General",
                "Fluxcord", List.of(), List.of(), List.of());
        return new PersonaSnapshot(new Persona("Fluxcord", List.of(), "neutre", Locale.FRANCE, ""),
                Mood.neutral(START), context,
                List.of(new PersonaSnapshot.Acquaintance("u1", "Victor",
                        PersonaSnapshot.Acquaintance.Level.REGULAR, 10)));
    }

    private void somebodySpeaks() {
        conversation.hear("u1", "Victor", new PcmAudio(new byte[960], 24_000, 1));
    }

    private void silenceFalls() {
        now.addAndGet(SILENCE_MS + 100);
        conversation.tick();
    }

    private boolean sentAny(String fragment) {
        return sent.stream().anyMatch(frame -> frame.contains(fragment));
    }

    // ---------------------------------------------------------------- what counts as activity

    /**
     * MEASURED, 2026-10-04. The idle clock used to be refreshed by every audio packet, and JDA delivers
     * packets for a chair, a keyboard or a fan — so the quiet window could never elapse in a room that was
     * not silent. The session WakeGate opens in order to close it again stayed open, and billed, for as
     * long as anybody was in the channel.
     */
    @Test
    void noiseDoesNotCountAsActivityAndCannotHoldASessionOpen() {
        long before = conversation.lastActivityMs();

        now.addAndGet(10_000);
        somebodySpeaks();

        assertEquals(before, conversation.lastActivityMs(),
                "a packet is not a conversation; only something heard or answered is");
    }

    /** And the other half: a sentence the service wrote down does hold it open. */
    @Test
    void somethingActuallyHeardIsActivity() {
        long before = conversation.lastActivityMs();

        now.addAndGet(10_000);
        events.accept(new RealtimeProtocol.Event.HeardFromSomebody("Fluxcord, tu es la ?"));

        assertTrue(conversation.lastActivityMs() > before);
    }

    // ---------------------------------------------------------------- closing the turn

    @Test
    void aTurnIsClosedWhenNobodyHasSpokenForAMoment() {
        // MEASURED against the real service: server-side detection has to hear silence to end a turn, and
        // JDA stops delivering packets the moment somebody stops talking - so nothing would ever end it.
        somebodySpeaks();

        assertFalse(sentAny("input_audio_buffer.commit"), "not while they are still talking");

        silenceFalls();

        assertTrue(sentAny("input_audio_buffer.commit"));
    }

    @Test
    void silenceThatIsNotLongEnoughClosesNothing() {
        somebodySpeaks();
        now.addAndGet(SILENCE_MS - 200);

        conversation.tick();

        assertFalse(sentAny("input_audio_buffer.commit"), "a pause for breath is not the end of a sentence");
    }

    @Test
    void aTickWithNoTurnOpenDoesNothingAtAll() {
        silenceFalls();

        assertTrue(sent.isEmpty());
    }

    @Test
    void theTurnIsClosedOnceAndReopensOnTheNextPacket() {
        somebodySpeaks();
        silenceFalls();
        silenceFalls();

        assertEquals(1, sent.stream().filter(f -> f.contains("input_audio_buffer.commit")).count());

        somebodySpeaks();
        silenceFalls();

        assertEquals(2, sent.stream().filter(f -> f.contains("input_audio_buffer.commit")).count());
    }

    // ---------------------------------------------------------------- which turns are answered

    @Test
    void aSentenceThatNamesTheBotIsAnswered() {
        somebodySpeaks();
        silenceFalls();
        sent.clear();

        events.accept(new RealtimeProtocol.Event.HeardFromSomebody("Fluxcord, il est quelle heure ?"));

        assertTrue(sentAny("response.create"));
    }

    @Test
    void aSentenceAboutSomethingElseIsHeardAndRememberedButNotAnswered() {
        // The whole point. Eight people talking is eight transcriptions and no interruptions.
        somebodySpeaks();
        silenceFalls();
        sent.clear();

        events.accept(new RealtimeProtocol.Event.HeardFromSomebody("il fait beau, on sort ce week-end ?"));

        assertFalse(sentAny("response.create"), "it was not talking to us");
        assertEquals(1, remembered.size(), "but the bot heard it and keeps it");
        assertEquals("il fait beau, on sort ce week-end ?", remembered.get(0).text());
    }

    @Test
    void everythingHeardIsRememberedWhetherOrNotItWasAnswered() {
        events.accept(new RealtimeProtocol.Event.HeardFromSomebody("premiere phrase"));
        events.accept(new RealtimeProtocol.Event.HeardFromSomebody("Fluxcord, deuxieme"));

        assertEquals(List.of("premiere phrase", "Fluxcord, deuxieme"),
                remembered.stream().map(Turn::text).toList());
    }

    // ---------------------------------------------------------------- interruption

    @Test
    void theBotIsNotCutOffByPeopleTalkingAmongstThemselves() {
        // What this replaces: any noise at all stopping the bot mid-sentence.
        events.accept(new RealtimeProtocol.Event.AudioDelta(new PcmAudio(new byte[960], 24_000, 1)));
        sent.clear();

        events.accept(new RealtimeProtocol.Event.HeardFromSomebody("tu as vu le match hier ?"));

        assertFalse(sentAny("response.cancel"));
        assertEquals(0, stops.get(), "nothing was dropped from the playback queue");
    }

    @Test
    void theBotIsCutOffWhenSomebodyAsksItSomethingElse() {
        events.accept(new RealtimeProtocol.Event.AudioDelta(new PcmAudio(new byte[960], 24_000, 1)));
        sent.clear();

        events.accept(new RealtimeProtocol.Event.HeardFromSomebody("Fluxcord, arrete"));

        assertTrue(sentAny("response.cancel"));
        assertEquals(1, stops.get(), "and what was queued on this side is dropped too");
    }

    @Test
    void thereIsNothingToInterruptWhenTheBotIsNotTalking() {
        events.accept(new RealtimeProtocol.Event.HeardFromSomebody("Fluxcord, salut"));

        assertFalse(sentAny("response.cancel"));
        assertEquals(0, stops.get());
    }

    @Test
    void anAnswerThatFinishedLeavesNothingToInterrupt() {
        events.accept(new RealtimeProtocol.Event.AudioDelta(new PcmAudio(new byte[960], 24_000, 1)));
        events.accept(new RealtimeProtocol.Event.ResponseDone());
        sent.clear();

        events.accept(new RealtimeProtocol.Event.HeardFromSomebody("Fluxcord, encore"));

        assertFalse(sentAny("response.cancel"));
    }

    // ---------------------------------------------------------------- the other service's control flow

    @Test
    void onAServiceWhereEndingTheTurnAnswersItTheTurnIsHeldOpenUntilAddressed() {
        // Google has one gesture for both, so an utterance nobody addressed to the bot cannot be closed
        // without also asking for an answer - it is left open and the words keep accumulating.
        open(new GeminiRealtime("gemini-2.5-flash-native-audio-latest"));

        somebodySpeaks();
        events.accept(new RealtimeProtocol.Event.HeardDelta("il fait "));
        events.accept(new RealtimeProtocol.Event.HeardDelta("beau"));
        silenceFalls();

        assertFalse(sentAny("activityEnd"), "closing it would be asking for an answer");

        events.accept(new RealtimeProtocol.Event.HeardDelta(", Fluxcord ?"));
        silenceFalls();

        assertTrue(sentAny("activityEnd"), "now it has been addressed");
        assertEquals(1, remembered.size());
        assertEquals("il fait beau, Fluxcord ?", remembered.get(0).text(),
                "the fragments are one utterance, not three");
    }

    @Test
    void aTurnIsAnnouncedBeforeTheAudioOnAServiceThatNeedsTelling() {
        open(new GeminiRealtime("gemini-2.5-flash-native-audio-latest"));

        somebodySpeaks();

        assertTrue(sentAny("activityStart"));
    }
    @Test
    void aServiceHangingUpOnScheduleEndsTheSessionWithoutTellingTheChannel() {
        // The distinction that matters to whoever is in the voice channel: a session reaching its
        // documented age limit is housekeeping, a broken connection is not.
        events.accept(new RealtimeProtocol.Event.TranscriptDelta("j'allais dire"));

        events.accept(new RealtimeProtocol.Event.ClosingSoon("the service closes the session in 10s"));

        assertFalse(conversation.isOpen(), "and the owner can see it has to open another");
        assertEquals(1, remembered.size(), "what the bot had said is kept");
        assertEquals("j'allais dire", remembered.get(0).text());
    }

    @Test
    void aSecondWarningChangesNothing() {
        events.accept(new RealtimeProtocol.Event.ClosingSoon("first"));

        assertDoesNotThrow(() -> events.accept(new RealtimeProtocol.Event.ClosingSoon("second")));
    }


    // ---------------------------------------------------------------- greeting, and what is learned

    @Test
    void whoeverStartsTheConversationIsGreetedByNameAndToldNothingElse() {
        open(new GeminiRealtime("gemini-live-1"));

        conversation.greet("u1", "Victor", java.time.LocalTime.of(21, 30),
                List.of(new Turn(START - 120_000, "u2", "Alice", "g1", "My Server", "c1", "General", "on mange")));

        assertEquals(2, sent.size(), "what was said before, then the request: " + sent);
        assertTrue(sent.getFirst().contains("2 minute(s) ago"), sent.getFirst());
        assertTrue(sent.getLast().contains("Victor") && sent.getLast().contains("21:30"), sent.getLast());
        assertTrue(sent.getLast().contains("\"turnComplete\":true"), sent.getLast());
    }

    @Test
    void onlyWhatIsSaidToTheBotAndItsAnswersAreReported() {
        open(new GeminiRealtime("gemini-live-1"));
        List<String> reported = new java.util.ArrayList<>();
        conversation.reporting(turn -> reported.add(turn.text()));
        PcmAudio voice = new PcmAudio(new byte[960], 24_000, 1);

        conversation.offer(new Turn(START, "u2", "Alice", "g1", "My Server", "c1", "General", "on mange quoi"), voice);
        conversation.offer(new Turn(START, "u1", "Victor", "g1", "My Server", "c1", "General", "Fluxcord, salut"),
                voice);
        events.accept(new RealtimeProtocol.Event.TranscriptDelta("Salut !"));
        events.accept(new RealtimeProtocol.Event.ResponseDone());

        assertEquals(List.of("Fluxcord, salut", "Salut !"), reported);
    }

    // ---------------------------------------------------------------- old audio traded for text

    private static final PcmAudio VOICE = new PcmAudio(new byte[960], 24_000, 1);

    private void openLocally(long compactAfter) {
        conversation = new RealtimeConversation(
                LoggerFactory.getLogger(RealtimeTurnTakingTest.class), new GeminiRealtime("gemini-live-1"), now::get,
                List.of(), played::add, stops::incrementAndGet, remembered::add, message -> { },
                false, SILENCE_MS, spoken -> Address.addressed(spoken, List.of("Fluxcord")))
                .heardLocally(compactAfter).measuredBy(new RealtimeConversation.Meter() {
                    @Override
                    public void billed(RealtimeProtocol.Event.Usage usage, Turn asker) {
                        billed.add(usage);
                        billedTo.add(asker == null ? "" : asker.userId());
                    }
                });
        conversation.start(snapshot(), "You are Fluxcord.", "Puck", "bot-1", sink -> {
            if (!canOpen) {
                throw new IllegalStateException("no network");
            }
            events = sink;
            int mine = ++opened;
            return new RealtimeLink() {
                @Override
                public void send(String frame) {
                    sent.add(mine + frame);
                }

                @Override
                public void close() {
                    closed.add(mine);
                    sink.accept(new RealtimeProtocol.Event.Failure("the realtime connection closed: 1000"));
                }

                @Override
                public boolean isOpen() {
                    return !closed.contains(mine);
                }
            };
        }, List.of("Fluxcord"));
        events.accept(new RealtimeProtocol.Event.Ready());
    }

    private void exchange(String userId, String question, String answer, long audioIn) {
        conversation.offer(new Turn(now.get(), userId, userId, "g1", "My Server", "c1", "General", question), VOICE);
        events.accept(new RealtimeProtocol.Event.TranscriptDelta(answer));
        events.accept(new RealtimeProtocol.Event.ResponseDone());
        events.accept(new RealtimeProtocol.Event.Usage(2_000, audioIn, 0, 100, 100));
    }

    private void quiet() {
        now.addAndGet(2_000);
        conversation.tick();
    }

    @Test
    void oncePastTheLimitTheSessionIsReopenedWithWhatWasSaidAsText() {
        openLocally(1_000);
        exchange("u1", "Fluxcord, salut", "Salut !", 300);
        quiet();
        assertEquals(1, opened, "not worth it yet");

        exchange("u1", "Fluxcord, mets du jazz", "C'est lance.", 1_200);
        conversation.tick();
        assertEquals(1, opened, "nobody is left hanging: it waits for a silence");
        quiet();

        assertEquals(2, opened);
        assertTrue(closed.contains(1) && conversation.isOpen(), "the first is closed, and its end fails nothing");
        events.accept(new RealtimeProtocol.Event.Ready());
        String history = sent.stream().filter(frame -> frame.startsWith("2") && frame.contains("so far"))
                .findFirst().orElseThrow();
        assertTrue(history.contains("mets du jazz") && history.contains("C'est lance.") && history.contains("salut"),
                history);
        assertFalse(history.contains("inlineData"), "no audio in it");

        quiet();
        assertEquals(2, opened, "once is enough");
        exchange("u1", "Fluxcord, encore", "Voila.", 200);
        assertTrue(sent.getLast().startsWith("2"), "the conversation goes on in the new one");
    }

    @Test
    void aSessionThatCannotBeReopenedGoesOnAsItWas() {
        openLocally(1_000);
        exchange("u1", "Fluxcord, salut", "Salut !", 1_200);
        canOpen = false;
        quiet();
        quiet();

        assertTrue(conversation.isOpen());
        exchange("u1", "Fluxcord, encore", "Voila.", 1_300);
        assertTrue(sent.getLast().startsWith("1"));
    }

    @Test
    void itIsNeverReopenedWhenSwitchedOff() {
        openLocally(0);
        exchange("u1", "Fluxcord, salut", "Salut !", 50_000);
        quiet();

        assertEquals(1, opened);
    }

    @Test
    void theServiceIsNotPaidToWriteDownWhatTheLocalTranscriberAlreadyDid() {
        openLocally(0);

        assertTrue(sent.getFirst().contains("outputAudioTranscription"), sent.getFirst());
        assertFalse(sent.getFirst().contains("inputAudioTranscription"), sent.getFirst());
    }

    @Test
    void aBillGoesToWhoeverAskedEvenWhenTheNextPersonIsAlreadyBeingAnswered() {
        openLocally(0);
        conversation.offer(new Turn(now.get(), "u1", "u1", "g1", "S", "c1", "C", "Fluxcord, salut"), VOICE);
        conversation.offer(new Turn(now.get(), "u2", "u2", "g1", "S", "c1", "C", "Fluxcord, et moi ?"), VOICE);
        events.accept(new RealtimeProtocol.Event.ResponseDone());
        events.accept(new RealtimeProtocol.Event.Usage(1, 1, 0, 1, 1));
        events.accept(new RealtimeProtocol.Event.ResponseDone());
        events.accept(new RealtimeProtocol.Event.Usage(1, 1, 0, 1, 1));

        assertEquals(List.of("u1", "u2"), billedTo);
    }

    /** Seen in production, 2026-12-20: two "answers" of the first thirteen had no token at all. */
    @Test
    void aBillForNothingIsNotAnAnswerAndForgetsNothing() {
        openLocally(1_000);
        exchange("u1", "Fluxcord, mets du jazz", "C'est lance.", 1_200);
        events.accept(new RealtimeProtocol.Event.Usage(0, 0, 0, 0, 0));

        assertEquals(1, billed.size());
        quiet();
        assertEquals(2, opened, "the session still holds the audio that makes reopening it worth it");
    }
}
