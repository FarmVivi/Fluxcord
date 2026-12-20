package fr.farmvivi.fluxcord.plugins.aiaudio.realtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import fr.farmvivi.fluxcord.api.audio.PcmAudio;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.ChatModel;
import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Google's Live API dialect, frame by frame.
 *
 * <p>This is where the risk of the second provider lives: the conversation logic did not change, so what can
 * still be wrong is the spelling of a field, and only a test that reads the JSON catches that. Nothing here
 * has been run against the real service — these tests pin the protocol as published, which is the most that
 * can be verified from this repository, and they are the first thing to re-read if it misbehaves.
 *
 * <p>Four of them exist because of a difference from OpenAI that could silently half-work: the rates differ
 * per direction, the model is named in the frame, the key goes in the URL, and one frame says several things.
 */
class GeminiRealtimeTest {

    private static final ChatModel.Tool A_TOOL = new ChatModel.Tool("search_the_web", "Search the web",
            new LinkedHashMap<>(Map.of("query", ChatModel.Tool.Parameter.requiredString("what to look for"))));

    private final GeminiRealtime gemini = new GeminiRealtime("gemini-3.8-live");

    private static JsonObject frame(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

    // ---------------------------------------------------------------- the setup frame

    @Test
    void theModelIsNamedInTheFrameBecauseThisApiDoesNotTakeItInTheUrl() {
        JsonObject setup = frame(gemini.session("You are Fluxcord.", "Puck", List.of()))
                .getAsJsonObject("setup");

        assertEquals("models/gemini-3.8-live", setup.get("model").getAsString());
    }

    @Test
    void theResourcePrefixIsAddedWhenItWasLeftOutAndNotDoubled() {
        assertEquals("models/x", new GeminiRealtime("x").model());
        assertEquals("models/x", new GeminiRealtime("models/x").model());
        assertEquals("models/x", new GeminiRealtime("  models/x  ").model());
    }

    @Test
    void theSessionAsksForSpeechAndNamesTheVoiceWhereThisApiPutsIt() {
        JsonObject setup = frame(gemini.session("You are Fluxcord.", "Puck", List.of()))
                .getAsJsonObject("setup");
        JsonObject config = setup.getAsJsonObject("generationConfig");

        assertEquals("AUDIO", config.getAsJsonArray("responseModalities").get(0).getAsString());
        assertEquals("Puck", config.getAsJsonObject("speechConfig")
                .getAsJsonObject("voiceConfig").getAsJsonObject("prebuiltVoiceConfig")
                .get("voiceName").getAsString());
    }

    @Test
    void theInstructionsTravelAsAContentObject() {
        JsonObject setup = frame(gemini.session("You are Fluxcord.", "Puck", List.of()))
                .getAsJsonObject("setup");

        assertEquals("You are Fluxcord.", setup.getAsJsonObject("systemInstruction")
                .getAsJsonArray("parts").get(0).getAsJsonObject().get("text").getAsString());
    }

    @Test
    void bothSidesAreTranscribedBecauseTheMemoryKeepsWords() {
        // Not optional for this plugin: a session that only exchanged audio would leave nothing behind.
        JsonObject setup = frame(gemini.session("x", "Puck", List.of())).getAsJsonObject("setup");

        assertTrue(setup.has("inputAudioTranscription"));
        assertTrue(setup.has("outputAudioTranscription"));
    }

    @Test
    void toolsGoInOneGroupOfFunctionDeclarations() {
        // One Tool carrying every function, not one entry per function: the other shape is OpenAI's.
        JsonObject setup = frame(gemini.session("x", "Puck", List.of(A_TOOL))).getAsJsonObject("setup");

        JsonObject declaration = setup.getAsJsonArray("tools").get(0).getAsJsonObject()
                .getAsJsonArray("functionDeclarations").get(0).getAsJsonObject();
        assertEquals("search_the_web", declaration.get("name").getAsString());
        assertEquals("object", declaration.getAsJsonObject("parameters").get("type").getAsString());
        assertEquals("query", declaration.getAsJsonObject("parameters")
                .getAsJsonArray("required").get(0).getAsString());
    }

    @Test
    void theLanguageAndTheVocabularyTravelInTheSetupFrame() {
        JsonObject setup = frame(gemini.session(new RealtimeProtocol.SessionConfig(
                "x", "Puck", List.of(A_TOOL), false, List.of("Chris"), "fr-FR"))).getAsJsonObject("setup");

        assertEquals("fr-FR", setup.getAsJsonObject("generationConfig").getAsJsonObject("speechConfig")
                .get("languageCode").getAsString());
        JsonObject transcription = setup.getAsJsonObject("inputAudioTranscription");
        assertEquals("fr-FR", transcription.getAsJsonArray("languageCodes").get(0).getAsString());
        assertEquals("Chris", transcription.getAsJsonArray("customVocabulary").get(0).getAsString());
        assertEquals("BLOCKING", setup.getAsJsonArray("tools").get(0).getAsJsonObject()
                .getAsJsonArray("functionDeclarations").get(0).getAsJsonObject().get("behavior").getAsString());
    }

    @Test
    void nothingIsSaidAboutALanguageOrAVocabularyThatIsNotKnown() {
        JsonObject setup = frame(gemini.session("x", "Puck", List.of())).getAsJsonObject("setup");

        assertFalse(setup.getAsJsonObject("generationConfig").getAsJsonObject("speechConfig").has("languageCode"));
        assertTrue(setup.getAsJsonObject("inputAudioTranscription").isEmpty());
    }

    @Test
    void aFirstGenerationModelKeepsTheFrameItWasMeasuredWith() {
        // The 2.5 models choose the language themselves and do not accept being told one.
        String sent = new GeminiRealtime("gemini-2.5-flash-native-audio-latest")
                .session(new RealtimeProtocol.SessionConfig(
                        "x", "Puck", List.of(A_TOOL), false, List.of("Chris"), "fr-FR"));

        assertFalse(sent.contains("languageCode"), sent);
        assertFalse(sent.contains("customVocabulary"), sent);
        assertFalse(sent.contains("behavior"), sent);
    }

    @Test
    void noVoiceMeansNoSpeechConfigRatherThanAnEmptyOne() {
        JsonObject config = frame(gemini.session("x", "  ", List.of()))
                .getAsJsonObject("setup").getAsJsonObject("generationConfig");

        assertFalse(config.has("speechConfig"));
    }

    // ---------------------------------------------------------------- audio out

    @Test
    void audioIsSentAtSixteenKilohertzWhichIsNotWhatItComesBackAt() {
        // The difference from OpenAI that would be silent: there, both directions are 24 kHz.
        PcmAudio discord = new PcmAudio(new byte[PcmAudio.DISCORD_FRAME_SIZE],
                PcmAudio.DISCORD_SAMPLE_RATE, PcmAudio.DISCORD_CHANNELS);

        JsonObject blob = frame(gemini.appendAudio(discord))
                .getAsJsonObject("realtimeInput").getAsJsonObject("audio");

        assertEquals("audio/pcm;rate=16000", blob.get("mimeType").getAsString());
        assertEquals(GeminiRealtime.INPUT_SAMPLE_RATE, gemini.inputSampleRate());
        byte[] sent = Base64.getDecoder().decode(blob.get("data").getAsString());
        // 20 ms of 16 kHz mono 16-bit: a third of what Discord delivered, resampled and downmixed.
        assertEquals(16_000 / 50 * 2, sent.length);
    }

    @Test
    void audioAlreadyAtTheRightRateIsNotResampledForNothing() {
        PcmAudio ready = new PcmAudio(new byte[320], GeminiRealtime.INPUT_SAMPLE_RATE, 1);

        byte[] sent = Base64.getDecoder().decode(frame(gemini.appendAudio(ready))
                .getAsJsonObject("realtimeInput").getAsJsonObject("audio").get("data").getAsString());

        assertEquals(320, sent.length);
    }

    @Test
    void aRecordedSentenceIsOnePieceOfContentThatAsksForItsAnswer() {
        List<String> frames = gemini.spokenTurn("who", new PcmAudio(new byte[320], GeminiRealtime.INPUT_SAMPLE_RATE, 1));

        assertEquals(1, frames.size());
        JsonObject content = frame(frames.get(0)).getAsJsonObject("clientContent");
        assertTrue(content.get("turnComplete").getAsBoolean());
        JsonObject turn = content.getAsJsonArray("turns").get(0).getAsJsonObject();
        assertEquals("user", turn.get("role").getAsString());
        assertEquals("who", turn.getAsJsonArray("parts").get(0).getAsJsonObject().get("text").getAsString());
        assertEquals("audio/pcm;rate=16000", turn.getAsJsonArray("parts").get(1).getAsJsonObject()
                .getAsJsonObject("inlineData").get("mimeType").getAsString());
    }

    @Test
    void aTurnIsOpenedAndClosedWithActivityMarkers() {
        // MEASURED, 2026-10-03: with automaticActivityDetection disabled the service answers nothing
        // between these two markers, while still streaming the input transcription - which is what lets
        // the plugin read who was being addressed before deciding to answer.
        assertTrue(frame(gemini.beginTurn()).getAsJsonObject("realtimeInput").has("activityStart"));
        assertTrue(frame(gemini.commitAudio()).getAsJsonObject("realtimeInput").has("activityEnd"));
    }

    @Test
    void endingTheTurnIsAlsoHowAnAnswerIsAskedFor() {
        // The one place the two services disagree about control flow, and the reason the flag exists.
        assertTrue(gemini.answersOnTurnEnd());
    }

    @Test
    void theTurnPolicyIsDeclaredInTheSetupFrame() {
        JsonObject mine = frame(gemini.session(new RealtimeProtocol.SessionConfig(
                "x", "Puck", List.of(), false, List.of()))).getAsJsonObject("setup")
                .getAsJsonObject("realtimeInputConfig");

        assertTrue(mine.getAsJsonObject("automaticActivityDetection").get("disabled").getAsBoolean());
        // Without this, anybody making a noise cuts the bot off; in a channel with eight people in it the
        // bot never finishes a sentence.
        assertEquals("NO_INTERRUPTION", mine.get("activityHandling").getAsString());

        JsonObject theirs = frame(gemini.session(new RealtimeProtocol.SessionConfig(
                "x", "Puck", List.of(), true, List.of()))).getAsJsonObject("setup")
                .getAsJsonObject("realtimeInputConfig");

        assertFalse(theirs.has("automaticActivityDetection"), "the service detects it for itself");
        assertEquals("START_OF_ACTIVITY_INTERRUPTS", theirs.get("activityHandling").getAsString());
    }

    @Test
    void thereIsNothingToSendForAnswerNowOrForCancel() {
        // Both are the server's decision here. An empty frame is how a dialect says so, and the
        // conversation drops it rather than inventing a frame this API does not define.
        assertEquals("", gemini.createResponse());
        assertEquals("", gemini.cancelResponse());
    }

    @Test
    void theSpeakerIsNamedWithoutEndingTheirTurn() {
        JsonObject content = frame(gemini.speakerChanged("Victor")).getAsJsonObject("clientContent");

        JsonObject turn = content.getAsJsonArray("turns").get(0).getAsJsonObject();
        assertEquals("user", turn.get("role").getAsString());
        assertEquals("\"Victor\" is speaking now.",
                turn.getAsJsonArray("parts").get(0).getAsJsonObject().get("text").getAsString());
        // Ending it here would make the model answer the label instead of the sentence that follows.
        assertFalse(content.get("turnComplete").getAsBoolean());
    }

    @Test
    void aToolResultCarriesTheFunctionsNameAndNotOnlyItsId() {
        // The reason toolResults takes whole calls: OpenAI matches on the id alone, this one does not.
        List<String> frames = gemini.toolResults(List.of(new RealtimeProtocol.ToolOutcome(
                new ChatModel.ToolCall("call_abc", "search_the_web", "{}"), "it says Spain won")));
        JsonObject response = frame(frames.get(0))
                .getAsJsonObject("toolResponse").getAsJsonArray("functionResponses").get(0).getAsJsonObject();

        assertEquals("call_abc", response.get("id").getAsString());
        assertEquals("search_the_web", response.get("name").getAsString());
        assertEquals("it says Spain won", response.getAsJsonObject("response").get("result").getAsString());
    }

    @Test
    void everyResultOfABatchGoesBackInOneFrameBecauseTheApiAnswersTheBatchNotTheCall() {
        // Published contract: the client answers a toolCall "with a list of FunctionResponse objects". One
        // frame per result made the service act on the first and start speaking, dropping the rest - which
        // is how a request for ten tracks added two.
        List<String> frames = gemini.toolResults(List.of(
                new RealtimeProtocol.ToolOutcome(new ChatModel.ToolCall("a", "one", "{}"), "first"),
                new RealtimeProtocol.ToolOutcome(new ChatModel.ToolCall("b", "two", "{}"), "second"),
                new RealtimeProtocol.ToolOutcome(new ChatModel.ToolCall("c", "three", "{}"), "third")));

        assertEquals(1, frames.size(), "one toolResponse, however many calls it answers");
        JsonArray responses = frame(frames.get(0))
                .getAsJsonObject("toolResponse").getAsJsonArray("functionResponses");
        assertEquals(3, responses.size());
        assertEquals("one", responses.get(0).getAsJsonObject().get("name").getAsString());
        assertEquals("three", responses.get(2).getAsJsonObject().get("name").getAsString());
    }

    @Test
    void nothingToAnswerSendsNothing() {
        assertTrue(gemini.toolResults(List.of()).isEmpty());
    }

    // ---------------------------------------------------------------- the handshake

    @Test
    void theKeyGoesInTheUrlAndNotInAHeader() {
        assertEquals(Map.of(), gemini.headers("AIza-secret"));
        assertEquals(GeminiRealtime.DEFAULT_URL + "?key=AIza-secret",
                gemini.endpoint(GeminiRealtime.DEFAULT_URL, "AIza-secret"));
    }

    @Test
    void aUrlThatAlreadyHasAQueryGainsTheKeyWithAnAmpersand() {
        assertEquals("wss://host/path?x=1&key=k", gemini.endpoint("wss://host/path?x=1", "k"));
    }

    @Test
    void aUrlThatCarriesItsOwnKeyIsLeftAlone() {
        assertEquals("wss://host/path?key=mine", gemini.endpoint("wss://host/path?key=mine", "other"));
    }

    @Test
    void noKeyMeansTheUrlAsConfigured() {
        assertEquals("wss://host/path", gemini.endpoint("wss://host/path", ""));
        assertEquals(GeminiRealtime.DEFAULT_URL, gemini.endpoint("", "   "));
    }

    // ---------------------------------------------------------------- reading frames

    @Test
    void audioComesBackAtTheRateTheFrameDeclares() {
        String voice = Base64.getEncoder().encodeToString(new byte[480]);
        String json = "{\"serverContent\":{\"modelTurn\":{\"parts\":[{\"inlineData\":"
                + "{\"mimeType\":\"audio/pcm;rate=24000\",\"data\":\"" + voice + "\"}}]}}}";

        var event = assertInstanceOf(RealtimeProtocol.Event.AudioDelta.class, gemini.parse(json));

        assertEquals(24_000, event.audio().sampleRate());
        assertEquals(480, event.audio().samples().length);
    }

    @Test
    void severalAudioPartsOfOneTurnAreJoinedRatherThanLosingAll_butTheFirst() {
        String half = Base64.getEncoder().encodeToString(new byte[100]);
        String json = "{\"serverContent\":{\"modelTurn\":{\"parts\":["
                + "{\"inlineData\":{\"mimeType\":\"audio/pcm;rate=24000\",\"data\":\"" + half + "\"}},"
                + "{\"inlineData\":{\"mimeType\":\"audio/pcm;rate=24000\",\"data\":\"" + half + "\"}}]}}}";

        var event = assertInstanceOf(RealtimeProtocol.Event.AudioDelta.class, gemini.parse(json));

        assertEquals(200, event.audio().samples().length, "consecutive samples of the same sentence");
    }

    @Test
    void oneFrameCanSayThreeThingsAndAllThreeAreActedOn() {
        // The reason parseAll exists. Returning only the audio would mean a turn that is never recorded.
        String voice = Base64.getEncoder().encodeToString(new byte[48]);
        String json = "{\"serverContent\":{"
                + "\"modelTurn\":{\"parts\":[{\"inlineData\":{\"mimeType\":\"audio/pcm;rate=24000\","
                + "\"data\":\"" + voice + "\"}}]},"
                + "\"outputTranscription\":{\"text\":\"bonjour\"},"
                + "\"turnComplete\":true}}";

        List<RealtimeProtocol.Event> events = gemini.parseAll(json);

        assertEquals(3, events.size(), String.valueOf(events));
        assertInstanceOf(RealtimeProtocol.Event.AudioDelta.class, events.get(0));
        assertInstanceOf(RealtimeProtocol.Event.TranscriptDelta.class, events.get(1));
        assertInstanceOf(RealtimeProtocol.Event.ResponseDone.class, events.get(2));
    }

    @Test
    void anInterruptionIsReportedFirstBecauseWhatFollowsItWasAbandoned() {
        List<RealtimeProtocol.Event> events = gemini.parseAll(
                "{\"serverContent\":{\"interrupted\":true,\"turnComplete\":true}}");

        assertInstanceOf(RealtimeProtocol.Event.SpeechStarted.class, events.get(0));
        assertInstanceOf(RealtimeProtocol.Event.ResponseDone.class, events.get(1));
    }

    @Test
    void whatSomebodySaidArrivesInFragmentsAndIsLabelledAsOne() {
        // MEASURED, 2026-10-03: this API streams the input transcription in pieces - "Une", "fai", "t" -
        // exactly as it streams the output one. Treated as finished utterances they would write one memory
        // entry per syllable, so they are deltas and the caller accumulates them.
        var event = assertInstanceOf(RealtimeProtocol.Event.HeardDelta.class,
                gemini.parse("{\"serverContent\":{\"inputTranscription\":{\"text\":\"quelle heure\"}}}"));

        assertEquals("quelle heure", event.text());
    }

    @Test
    void aToolCallCarriesItsArgumentsAsTextTheWayEveryToolSourceReadsThem() {
        var event = assertInstanceOf(RealtimeProtocol.Event.ToolCalled.class, gemini.parse(
                "{\"toolCall\":{\"functionCalls\":[{\"id\":\"c1\",\"name\":\"search_the_web\","
                        + "\"args\":{\"query\":\"qui a gagné\"}}]}}"));

        assertEquals(1, event.calls().size());
        assertEquals("c1", event.calls().get(0).id());
        assertEquals("search_the_web", event.calls().get(0).name());
        assertEquals("{\"query\":\"qui a gagné\"}", event.calls().get(0).arguments());
    }

    @Test
    void severalToolCallsInOneFrameStayOneBatchBecauseThatIsHowTheyAreAnswered() {
        List<RealtimeProtocol.Event> events = gemini.parseAll(
                "{\"toolCall\":{\"functionCalls\":["
                        + "{\"id\":\"a\",\"name\":\"one\",\"args\":{}},"
                        + "{\"id\":\"b\",\"name\":\"two\",\"args\":{}}]}}");

        assertEquals(1, events.size(), "one event for the frame, not one per call");
        var called = assertInstanceOf(RealtimeProtocol.Event.ToolCalled.class, events.get(0));
        assertEquals(List.of("one", "two"), called.calls().stream().map(ChatModel.ToolCall::name).toList());
    }

    @Test
    void aCallWithoutArgumentsStillHasAnEmptyObjectToParse() {
        var event = assertInstanceOf(RealtimeProtocol.Event.ToolCalled.class,
                gemini.parse("{\"toolCall\":{\"functionCalls\":[{\"id\":\"c\",\"name\":\"n\"}]}}"));

        assertEquals("{}", event.calls().get(0).arguments());
    }

    @Test
    void theHandshakeBeingCompleteIsNotSomethingToActOn() {
        assertInstanceOf(RealtimeProtocol.Event.Ready.class, gemini.parse("{\"setupComplete\":{}}"));
    }

    @Test
    void anythingUnrecognisedIsIgnoredRatherThanTreatedAsBroken() {
        // These APIs gain features; a dialect that fails on an unknown frame breaks every time they do.
        assertInstanceOf(RealtimeProtocol.Event.Ignored.class,
                gemini.parse("{\"sessionResumptionUpdate\":{\"newHandle\":\"h\"}}"));
        assertInstanceOf(RealtimeProtocol.Event.Ignored.class,
                gemini.parse("{\"serverContent\":{\"generationComplete\":true}}"));
    }

    @Test
    void theServiceWarningThatItIsAboutToHangUpIsNotAnError() {
        // MEASURED limit: an audio-only session lasts about fifteen minutes and this arrives first. Shown
        // to the channel as a failure it would be noise - nobody there did anything wrong.
        var event = assertInstanceOf(RealtimeProtocol.Event.ClosingSoon.class,
                gemini.parse("{\"goAway\":{\"timeLeft\":\"10s\"}}"));

        assertTrue(event.reason().contains("10s"), event.reason());
        assertInstanceOf(RealtimeProtocol.Event.ClosingSoon.class, gemini.parse("{\"goAway\":{}}"));
    }

    @Test
    void anErrorIsReportedInWordsAUserCouldBeShown() {
        var event = assertInstanceOf(RealtimeProtocol.Event.Failure.class,
                gemini.parse("{\"error\":{\"code\":429,\"message\":\"quota exceeded\"}}"));

        assertEquals("quota exceeded", event.message());
    }

    @Test
    void somethingThatIsNotJsonIsAFailureAndNotAnException() {
        assertInstanceOf(RealtimeProtocol.Event.Failure.class, gemini.parse("<html>502</html>"));
        assertInstanceOf(RealtimeProtocol.Event.Ignored.class, gemini.parse("   "));
    }

    @Test
    void audioThatIsNotBase64IsReportedRatherThanThrown() {
        assertInstanceOf(RealtimeProtocol.Event.Failure.class, gemini.parse(
                "{\"serverContent\":{\"modelTurn\":{\"parts\":[{\"inlineData\":{\"data\":\"!!!\"}}]}}}"));
    }

    @Test
    void aRateTheFrameDoesNotStateFallsBackToWhatTheApiPublishes() {
        assertEquals(GeminiRealtime.OUTPUT_SAMPLE_RATE,
                GeminiRealtime.rateOf("audio/pcm", GeminiRealtime.OUTPUT_SAMPLE_RATE));
        assertEquals(GeminiRealtime.OUTPUT_SAMPLE_RATE,
                GeminiRealtime.rateOf(null, GeminiRealtime.OUTPUT_SAMPLE_RATE));
        assertEquals(GeminiRealtime.OUTPUT_SAMPLE_RATE,
                GeminiRealtime.rateOf("audio/pcm;rate=", GeminiRealtime.OUTPUT_SAMPLE_RATE));
        assertEquals(8_000, GeminiRealtime.rateOf("audio/pcm;rate=8000;channels=1", 24_000));
    }

    @Test
    void whatAnAnswerCostIsReadAlongsideWhatItSays() {
        List<RealtimeProtocol.Event> events = gemini.parseAll("{\"serverContent\":{\"turnComplete\":true},"
                + "\"usageMetadata\":{\"promptTokenCount\":1168,\"cachedContentTokenCount\":900,"
                + "\"responseTokenCount\":105,\"thoughtsTokenCount\":20,"
                + "\"promptTokensDetails\":[{\"modality\":\"TEXT\",\"tokenCount\":1136},"
                + "{\"modality\":\"AUDIO\",\"tokenCount\":32}],"
                + "\"responseTokensDetails\":[{\"modality\":\"AUDIO\",\"tokenCount\":105}]}}");

        assertEquals(List.of(new RealtimeProtocol.Event.ResponseDone(),
                new RealtimeProtocol.Event.Usage(1136, 32, 900, 20, 105)), events);
    }
}
