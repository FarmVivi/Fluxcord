package fr.farmvivi.fluxcord.plugins.aiaudio.realtime;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import fr.farmvivi.fluxcord.api.audio.PcmAudio;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.ChatModel;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/**
 * Google's Live API dialect ({@code BidiGenerateContent}).
 *
 * <p>It is a genuinely different protocol from the OpenAI Realtime API, not a variant: there is no {@code "type"} field,
 * and what happened is told by <em>which top-level key the frame has</em>.
 *
 * <p>Four differences cost real work and are worth naming, because each one is a way this could silently
 * half-work:
 * <ul>
 *   <li><strong>The rates differ in each direction.</strong> Input is 16 kHz, output is 24 kHz — unlike
 *       OpenAI, where both are 24. The output rate is read from the {@code mimeType} that comes with the
 *       audio rather than assumed, so a service that changes it does not leave the bot speaking at the wrong
 *       pitch.
 *   <li><strong>The model is named in the first frame</strong>, not in the URL, so this dialect is the only
 *       one that needs configuring.
 *   <li><strong>The key goes in the URL</strong>, as {@code ?key=}, and there is no Authorization header.
 *   <li><strong>One frame says several things.</strong> A {@code serverContent} can carry the audio, its
 *       transcription and the fact that the turn is over all at once — which is why
 *       {@link RealtimeProtocol#parseAll} exists. Returning only the first of those would mean a turn that is
 *       never written to the memory.
 * </ul>
 *
 * <p>Transcription is asked for explicitly: the memory keeps words, so a session that only exchanged audio would
 * leave nothing behind. {@code outputAudioTranscription} always, {@code inputAudioTranscription} unless the local
 * transcriber is the one listening.
 */
public final class GeminiRealtime implements RealtimeProtocol {

    /** What the API wants to be fed. */
    public static final int INPUT_SAMPLE_RATE = 16_000;

    /** What it speaks at, used when a frame arrives without saying. */
    public static final int OUTPUT_SAMPLE_RATE = 24_000;

    /** The published endpoint; the key is appended to it as a query parameter. */
    public static final String DEFAULT_URL = "wss://generativelanguage.googleapis.com/ws/"
            + "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent";

    /**
     * The field names this dialect reads and writes.
     *
     * <p>Named rather than repeated because a misspelling in one of three copies is not a
     * compile error and not a runtime error either: the field is simply absent, the frame parses
     * to nothing, and the bot goes quiet. That failure has already cost this plugin a day.
     */
    private static final String PARTS = "parts";
    private static final String ERROR = "error";
    private static final String SERVER_CONTENT = "serverContent";
    private static final String MODEL_TURN = "modelTurn";
    private static final String INLINE_DATA = "inlineData";
    private static final String FUNCTION_CALLS = "functionCalls";
    private static final String GO_AWAY = "goAway";

    private final String model;

    /**
     * @param model the model to open the session with; {@code models/} is prepended when it is missing,
     *              since that prefix is part of the resource name and easy to forget in a config file
     */
    public GeminiRealtime(String model) {
        String name = model == null ? "" : model.strip();
        this.model = name.startsWith("models/") ? name : "models/" + name;
    }

    /** @return the model as the setup frame names it, prefix included */
    public String model() {
        return model;
    }

    @Override
    public int inputSampleRate() {
        return INPUT_SAMPLE_RATE;
    }

    @Override
    public String session(SessionConfig config) {
        String instructions = config.instructions();
        String voice = config.voice();
        List<ChatModel.Tool> tools = config.tools();
        JsonObject generationConfig = new JsonObject();
        JsonArray modalities = new JsonArray();
        modalities.add("AUDIO");
        generationConfig.add("responseModalities", modalities);
        if (voice != null && !voice.isBlank()) {
            JsonObject prebuilt = new JsonObject();
            prebuilt.addProperty("voiceName", voice.strip());
            JsonObject voiceConfig = new JsonObject();
            voiceConfig.add("prebuiltVoiceConfig", prebuilt);
            JsonObject speechConfig = new JsonObject();
            speechConfig.add("voiceConfig", voiceConfig);
            if (!config.language().isEmpty() && !isFirstGeneration()) {
                // Without it a prebuilt voice is conditioned for en-US, whatever the prompt says.
                speechConfig.addProperty("languageCode", config.language());
            }
            generationConfig.add("speechConfig", speechConfig);
        }

        JsonObject setup = new JsonObject();
        setup.addProperty("model", model);
        setup.add("generationConfig", generationConfig);
        if (instructions != null && !instructions.isBlank()) {
            setup.add("systemInstruction", textContent(instructions));
        }
        if (tools != null && !tools.isEmpty()) {
            setup.add("tools", wireTools(tools, !isFirstGeneration()));
        }
        // The memory keeps words, so somebody has to write them down. When the local transcriber already does,
        // the service's own version is billed for nothing.
        if (!config.heardElsewhere()) {
            setup.add("inputAudioTranscription", inputTranscription(config));
        }
        setup.add("outputAudioTranscription", new JsonObject());
        setup.add("realtimeInputConfig", realtimeInput(config.serviceDecidesTurns()));

        JsonObject frame = new JsonObject();
        frame.add("setup", setup);
        return frame.toString();
    }

    /**
     * Who closes a turn, and whether the bot may be talked over.
     *
     * <p>MEASURED, 2026-10-03: with {@code automaticActivityDetection.disabled} the service waits for
     * {@code activityStart} and {@code activityEnd} and answers nothing in between, while still streaming
     * the input transcription — which is what lets this plugin read who was being addressed before deciding
     * to answer. {@code NO_INTERRUPTION} is the other half: without it, anybody making a noise cuts the bot
     * off mid-sentence, which in a channel with eight people in it means it never finishes a sentence.
     */
    private static JsonObject realtimeInput(boolean serviceDecidesTurns) {
        JsonObject realtimeInput = new JsonObject();
        if (!serviceDecidesTurns) {
            JsonObject detection = new JsonObject();
            detection.addProperty("disabled", true);
            realtimeInput.add("automaticActivityDetection", detection);
        }
        realtimeInput.addProperty("activityHandling",
                serviceDecidesTurns ? "START_OF_ACTIVITY_INTERRUPTS" : "NO_INTERRUPTION");
        return realtimeInput;
    }

    /**
     * How what people say is written down, with the words the transcriber could not guess.
     *
     * <p>MEASURED, 2026-12-19, on {@code gemini-live-1} with a synthetic French voice: "Chris" was never
     * written correctly without the vocabulary (0 of 16) and 12 times out of 16 with it. That text is what
     * decides whether the bot was named, so a misspelt name is an ignored question.
     */
    private JsonObject inputTranscription(SessionConfig config) {
        JsonObject transcription = new JsonObject();
        if (isFirstGeneration()) {
            return transcription;
        }
        if (!config.language().isEmpty()) {
            JsonArray languages = new JsonArray();
            languages.add(config.language());
            transcription.add("languageCodes", languages);
        }
        if (!config.vocabulary().isEmpty()) {
            JsonArray vocabulary = new JsonArray();
            config.vocabulary().forEach(vocabulary::add);
            transcription.add("customVocabulary", vocabulary);
        }
        return transcription;
    }

    /**
     * Whether this is a 2.5 model, which picks the language by itself, refuses to be told one and already
     * waits for its tools. It keeps the setup frame it was measured with.
     */
    private boolean isFirstGeneration() {
        return model.startsWith("models/gemini-2.5");
    }

    /** A {@code Content} holding one piece of text, the shape this API uses everywhere. */
    private static JsonObject textContent(String text) {
        JsonObject part = new JsonObject();
        part.addProperty("text", text);
        JsonArray parts = new JsonArray();
        parts.add(part);
        JsonObject content = new JsonObject();
        content.add(PARTS, parts);
        return content;
    }

    /**
     * One {@code Tool} carrying every function, rather than one entry per function.
     *
     * @param blocking whether to ask the model to wait for each result. Newer models do not by default, and
     *                 talk before knowing what happened: MEASURED, 2026-12-19, {@code gemini-4-live} said the
     *                 same sentence twice in 14 sessions of 20 without it and in none with it
     */
    private static JsonArray wireTools(List<ChatModel.Tool> tools, boolean blocking) {
        JsonArray declarations = new JsonArray();
        for (ChatModel.Tool tool : tools) {
            JsonObject entry = new JsonObject();
            entry.addProperty("name", tool.name());
            entry.addProperty("description", tool.description());
            entry.add("parameters", JsonSchema.of(tool));
            if (blocking) {
                entry.addProperty("behavior", "BLOCKING");
            }
            declarations.add(entry);
        }
        JsonObject group = new JsonObject();
        group.add("functionDeclarations", declarations);
        JsonArray wire = new JsonArray();
        wire.add(group);
        return wire;
    }

    @Override
    public String appendAudio(PcmAudio audio) {
        JsonObject realtimeInput = new JsonObject();
        realtimeInput.add("audio", blob(audio));
        JsonObject frame = new JsonObject();
        frame.add("realtimeInput", realtimeInput);
        return frame.toString();
    }

    private static JsonObject blob(PcmAudio audio) {
        PcmAudio wire = audio.sampleRate() == INPUT_SAMPLE_RATE && audio.channels() == CHANNELS
                ? audio
                : audio.resample(INPUT_SAMPLE_RATE, CHANNELS);
        JsonObject blob = new JsonObject();
        blob.addProperty("data", Base64.getEncoder().encodeToString(wire.samples()));
        blob.addProperty("mimeType", "audio/pcm;rate=" + INPUT_SAMPLE_RATE);
        return blob;
    }

    /**
     * The recording as one piece of content, and not streamed faster than it was spoken.
     *
     * <p>MEASURED, 2026-12-20, on {@code gemini-live-1}: first reaction 0.3 to 0.6 s after sending, for 3 s of
     * speech as for 10 s, where the stream took 1.3 to 3 s and once in a conversation was never answered at
     * all. The 2.5 models are not known to accept audio there, so they keep the stream.
     */
    @Override
    public List<String> spokenTurn(String context, PcmAudio audio) {
        if (isFirstGeneration()) {
            return RealtimeProtocol.super.spokenTurn(context, audio);
        }
        // One message and not two: each of them interrupts whatever the model is doing.
        JsonObject turn = textContent(context);
        JsonObject part = new JsonObject();
        part.add(INLINE_DATA, blob(audio));
        turn.getAsJsonArray(PARTS).add(part);
        return List.of(clientContent(turn, true));
    }

    /** @return true: "Clients should wait for a BidiGenerateContentSetupComplete message", says the reference */
    @Override
    public boolean waitsForSetup() {
        return true;
    }

    /**
     * @return {@code activityEnd}, which on this API both closes the turn and asks for the answer — see
     *         {@link #answersOnTurnEnd()}
     */
    @Override
    public String commitAudio() {
        return activity("activityEnd");
    }

    @Override
    public String beginTurn() {
        return activity("activityStart");
    }

    @Override
    public boolean answersOnTurnEnd() {
        return true;
    }

    private static String activity(String marker) {
        JsonObject realtimeInput = new JsonObject();
        realtimeInput.add(marker, new JsonObject());
        JsonObject frame = new JsonObject();
        frame.add("realtimeInput", realtimeInput);
        return frame.toString();
    }

    /**
     * @return nothing. The service answers as soon as it decides the turn is over, including after a tool
     *         result, so there is no frame that means "answer now" and sending one would be inventing it.
     */
    @Override
    public String createResponse() {
        return "";
    }

    /**
     * @return nothing. Interruption is the server's: it detects the overlap, stops generating and says so
     *         with {@code serverContent.interrupted}. What remains for this side is dropping the audio it
     *         already queued, which the caller does regardless.
     */
    @Override
    public String cancelResponse() {
        return "";
    }

    /**
     * Context, with the turn left open.
     *
     * <p>Open on purpose: naming the speaker or recalling what was said earlier is not a question, and
     * ending the turn here would make the model answer the label instead of the sentence that follows it.
     */
    @Override
    public String userText(String text) {
        return clientContent(text, false);
    }

    /**
     * A question, with the turn closed — which on this API is the same thing as asking for the answer, so
     * {@link #createResponse()} has nothing left to send.
     */
    @Override
    public String userAsked(String text) {
        return clientContent(text, true);
    }

    private static String clientContent(String text, boolean turnComplete) {
        return clientContent(textContent(text), turnComplete);
    }

    private static String clientContent(JsonObject turn, boolean turnComplete) {
        turn.addProperty("role", "user");
        JsonArray turns = new JsonArray();
        turns.add(turn);

        JsonObject clientContent = new JsonObject();
        clientContent.add("turns", turns);
        clientContent.addProperty("turnComplete", turnComplete);

        JsonObject frame = new JsonObject();
        frame.add("clientContent", clientContent);
        return frame.toString();
    }

    /**
     * @return one frame, whatever the batch size. Every result of a {@code toolCall} goes back in a single
     *         {@code toolResponse}, which is what the published contract asks for: answering them one frame
     *         at a time made the service act on the first and start speaking, dropping the rest.
     */
    @Override
    public List<String> toolResults(List<ToolOutcome> outcomes) {
        if (outcomes.isEmpty()) {
            return List.of();
        }
        JsonArray functionResponses = new JsonArray();
        for (ToolOutcome outcome : outcomes) {
            ChatModel.ToolCall call = outcome.call();
            JsonObject response = new JsonObject();
            response.addProperty("result", outcome.output());

            JsonObject functionResponse = new JsonObject();
            if (call.id() != null && !call.id().isBlank()) {
                functionResponse.addProperty("id", call.id());
            }
            functionResponse.addProperty("name", call.name());
            functionResponse.add("response", response);
            functionResponses.add(functionResponse);
        }
        JsonObject toolResponse = new JsonObject();
        toolResponse.add("functionResponses", functionResponses);

        JsonObject frame = new JsonObject();
        frame.add("toolResponse", toolResponse);
        return List.of(frame.toString());
    }

    /** @return no headers: this API authenticates by query parameter */
    @Override
    public Map<String, String> headers(String apiKey) {
        return Map.of();
    }

    @Override
    public String endpoint(String url, String apiKey) {
        String base = url == null || url.isBlank() ? DEFAULT_URL : url.strip();
        if (apiKey == null || apiKey.isBlank() || base.contains("key=")) {
            return base;
        }
        return base + (base.contains("?") ? "&" : "?") + "key="
                + java.net.URLEncoder.encode(apiKey.strip(), java.nio.charset.StandardCharsets.UTF_8);
    }

    @Override
    public Event parse(String frame) {
        List<Event> events = parseAll(frame);
        return events.get(0);
    }

    @Override
    public List<Event> parseAll(String frame) {
        if (frame == null || frame.isBlank()) {
            return List.of(new Event.Ignored("<empty>"));
        }
        JsonObject json;
        try {
            json = JsonParser.parseString(frame).getAsJsonObject();
        } catch (JsonParseException | IllegalStateException e) {
            return List.of(new Event.Failure("the service sent something that is not JSON"));
        }
        if (json.has(ERROR)) {
            return List.of(new Event.Failure(errorMessage(json)));
        }
        if (json.has("usageMetadata") && json.get("usageMetadata").isJsonObject()) {
            // Comes alone or along with what it is about, so it is taken out and the rest read as usual.
            Event usage = usage(json.remove("usageMetadata").getAsJsonObject());
            if (json.isEmpty()) {
                return List.of(usage);
            }
            List<Event> events = new ArrayList<>(parseAll(json.toString()));
            events.add(usage);
            return List.copyOf(events);
        }
        if (json.has("setupComplete")) {
            return List.of(new Event.Ready());
        }
        if (json.has(GO_AWAY)) {
            // MEASURED limit: an audio-only session lasts about fifteen minutes, and this arrives first.
            String left = json.get(GO_AWAY).isJsonObject()
                    ? string(json.getAsJsonObject(GO_AWAY), "timeLeft")
                    : "";
            return List.of(new Event.ClosingSoon(left.isEmpty()
                    ? "the service is about to close the session"
                    : "the service closes the session in " + left));
        }
        if (json.has("toolCall")) {
            return toolCalls(json.getAsJsonObject("toolCall"));
        }
        if (json.has(SERVER_CONTENT) && json.get(SERVER_CONTENT).isJsonObject()) {
            return serverContent(json.getAsJsonObject(SERVER_CONTENT));
        }
        return List.of(new Event.Ignored(json.keySet().stream().findFirst().orElse("<unknown>")));
    }

    private static Event usage(JsonObject usage) {
        long audioIn = tokens(usage, "promptTokensDetails", "AUDIO");
        long audioOut = tokens(usage, "responseTokensDetails", "AUDIO");
        return new Event.Usage(Math.max(0, number(usage, "promptTokenCount") - audioIn), audioIn,
                number(usage, "cachedContentTokenCount"),
                Math.max(0, number(usage, "responseTokenCount") - audioOut) + number(usage, "thoughtsTokenCount"),
                audioOut);
    }

    private static long tokens(JsonObject usage, String member, String modality) {
        long total = 0;
        if (usage.has(member) && usage.get(member).isJsonArray()) {
            for (JsonElement element : usage.getAsJsonArray(member)) {
                if (element.isJsonObject() && modality.equals(string(element.getAsJsonObject(), "modality"))) {
                    total += number(element.getAsJsonObject(), "tokenCount");
                }
            }
        }
        return total;
    }

    private static long number(JsonObject json, String member) {
        try {
            return json.has(member) ? json.get(member).getAsLong() : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /**
     * One {@code serverContent}, which may say up to three things.
     *
     * <p>The order matters and is the order below: an interruption first, because everything after it is
     * about an answer that has been abandoned; then the audio and the words; then the fact that the turn is
     * over, which is what makes the caller record it.
     */
    private List<Event> serverContent(JsonObject content) {
        List<Event> events = new ArrayList<>();
        if (bool(content, "interrupted")) {
            // Mapped to "somebody started talking" because that is what it means here and what the caller
            // does about it: stop speaking and keep what was actually said.
            events.add(new Event.SpeechStarted());
        }
        Event audio = audioOf(content);
        if (audio != null) {
            events.add(audio);
        }
        String spoken = transcript(content, "outputTranscription");
        if (!spoken.isEmpty()) {
            events.add(new Event.TranscriptDelta(spoken));
        }
        String heard = transcript(content, "inputTranscription");
        if (!heard.isEmpty()) {
            // A fragment, not an utterance: this API streams the input transcription like the output one.
            events.add(new Event.HeardDelta(heard));
        }
        if (bool(content, "turnComplete")) {
            events.add(new Event.ResponseDone());
        }
        if (events.isEmpty()) {
            events.add(new Event.Ignored("serverContent with nothing acted on"));
        }
        return List.copyOf(events);
    }

    /**
     * Every audio part of a model turn, joined into one.
     *
     * <p>Joined rather than reported separately because they are consecutive samples of the same sentence:
     * handing them over as one buffer is both correct and one fewer queue operation per frame.
     *
     * @return the audio, or null when this frame carried none
     */
    private Event audioOf(JsonObject content) {
        if (!content.has(MODEL_TURN) || !content.get(MODEL_TURN).isJsonObject()) {
            return null;
        }
        JsonObject turn = content.getAsJsonObject(MODEL_TURN);
        if (!turn.has(PARTS) || !turn.get(PARTS).isJsonArray()) {
            return null;
        }
        ByteArrayOutputStream samples = new ByteArrayOutputStream();
        int rate = OUTPUT_SAMPLE_RATE;
        for (JsonElement element : turn.getAsJsonArray(PARTS)) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject part = element.getAsJsonObject();
            if (!part.has(INLINE_DATA) || !part.get(INLINE_DATA).isJsonObject()) {
                continue;
            }
            JsonObject inline = part.getAsJsonObject(INLINE_DATA);
            String data = string(inline, "data");
            if (data.isEmpty()) {
                continue;
            }
            try {
                samples.writeBytes(Base64.getDecoder().decode(data));
            } catch (IllegalArgumentException e) {
                return new Event.Failure("the service sent audio that is not base64");
            }
            rate = rateOf(string(inline, "mimeType"), rate);
        }
        return samples.size() == 0 ? null
                : new Event.AudioDelta(new PcmAudio(samples.toByteArray(), rate, CHANNELS));
    }

    /**
     * The rate out of {@code audio/pcm;rate=24000}.
     *
     * <p>Read rather than assumed: the published input and output rates already differ, and a bot speaking at
     * the wrong pitch is a bug nobody would think to look for in a JSON parser.
     *
     * @param mimeType the declared type, possibly empty
     * @param fallback what to use when it says nothing usable
     * @return the sample rate in hertz
     */
    static int rateOf(String mimeType, int fallback) {
        if (mimeType == null) {
            return fallback;
        }
        int at = mimeType.indexOf("rate=");
        if (at < 0) {
            return fallback;
        }
        StringBuilder digits = new StringBuilder();
        for (int i = at + "rate=".length(); i < mimeType.length(); i++) {
            char c = mimeType.charAt(i);
            if (c < '0' || c > '9') {
                break;
            }
            digits.append(c);
        }
        if (digits.isEmpty()) {
            return fallback;
        }
        try {
            int rate = Integer.parseInt(digits.toString());
            return rate > 0 ? rate : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private List<Event> toolCalls(JsonObject toolCall) {
        if (!toolCall.has(FUNCTION_CALLS) || !toolCall.get(FUNCTION_CALLS).isJsonArray()) {
            return List.of(new Event.Ignored("a toolCall with no calls"));
        }
        // One event for the whole frame, not one per call: the batch is the unit the service answers in.
        List<ChatModel.ToolCall> calls = new ArrayList<>();
        for (JsonElement element : toolCall.getAsJsonArray(FUNCTION_CALLS)) {
            if (!element.isJsonObject()) {
                continue;
            }
            JsonObject call = element.getAsJsonObject();
            String name = string(call, "name");
            if (name.isEmpty()) {
                continue;
            }
            // The arguments arrive as an object; every tool source parses them from text, so they are
            // handed over the way the chat path hands them over.
            String arguments = call.has("args") && call.get("args").isJsonObject()
                    ? call.getAsJsonObject("args").toString()
                    : "{}";
            calls.add(new ChatModel.ToolCall(string(call, "id"), name, arguments));
        }
        return calls.isEmpty() ? List.of(new Event.Ignored("a toolCall with nothing callable"))
                : List.of(new Event.ToolCalled(List.copyOf(calls)));
    }

    private static String transcript(JsonObject content, String member) {
        if (!content.has(member) || !content.get(member).isJsonObject()) {
            return "";
        }
        return string(content.getAsJsonObject(member), "text");
    }

    private static String errorMessage(JsonObject json) {
        if (json.get(ERROR).isJsonObject()) {
            String message = string(json.getAsJsonObject(ERROR), "message");
            return message.isEmpty() ? "the service reported an error without a message" : message;
        }
        String flat = string(json, ERROR);
        return flat.isEmpty() ? "the service reported an error without a message" : flat;
    }

    private static boolean bool(JsonObject json, String member) {
        try {
            return json.has(member) && json.get(member).isJsonPrimitive()
                    && json.get(member).getAsBoolean();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String string(JsonObject json, String member) {
        return json.has(member) && json.get(member).isJsonPrimitive()
                ? json.get(member).getAsString()
                : "";
    }
}
