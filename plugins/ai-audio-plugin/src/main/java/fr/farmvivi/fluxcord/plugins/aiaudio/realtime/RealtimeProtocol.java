package fr.farmvivi.fluxcord.plugins.aiaudio.realtime;

import fr.farmvivi.fluxcord.api.audio.PcmAudio;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.ChatModel;

import java.util.List;
import java.util.Map;

/**
 * What a full-duplex service understands, as pure functions: frames in, frames out, nothing else.
 *
 * <p>Separated from the socket on purpose. A WebSocket conversation with a hosted service cannot be exercised
 * from a test, but <em>what we send</em> and <em>what we do with what arrives</em> can be, completely — which
 * is the same split the rest of this plugin uses to keep the untestable part down to a few lines of plumbing
 * ({@link RealtimeSession}).
 *
 * <p><strong>Why this is an interface rather than one class.</strong> There are two hosted services worth
 * talking to and they share no wire format at all: OpenAI names an event in a {@code "type"} field and takes
 * its model in the URL, Google puts the model in the first frame and tells you what happened by which
 * top-level key is present. The vocabulary above the wire is the same, though — audio arrives, somebody
 * spoke, the model wants a tool — so {@link Event} is shared and only the spelling differs. That is the
 * whole reason {@link RealtimeConversation} did not have to change to gain a second provider.
 *
 * <p>A dialect that has no frame for something returns an <strong>empty string</strong>, and the caller sends
 * nothing. This is not a shortcut: on Google's API interruption and the decision to answer are the server's
 * alone, so there is genuinely nothing to send, and an exception or a dummy frame would both be worse than
 * saying so.
 *
 * <p><strong>Neither dialect has been run against its real service from this repository.</strong> Both are
 * built from the published protocol. Everything below the socket is covered by tests, so what this plugin
 * does with a frame is known; whether the service sends that frame under that name is not.
 */
public interface RealtimeProtocol {

    /** Mono, which every one of these services wants. */
    int CHANNELS = 1;

    /**
     * @return the sample rate this service wants to be fed, in hertz; Discord's 48 kHz stereo is resampled to
     *         it on the way in
     */
    int inputSampleRate();

    /**
     * The opening frame: who the bot is, which voice it uses, and what it may call.
     *
     * <p>Server-side turn detection is asked for where it is optional, because that is what makes the
     * conversation full duplex — the service decides when somebody has stopped talking, instead of this
     * plugin polling for silence as the turn-based path has to.
     *
     * @param instructions the system prompt; operator-built, exactly as in the turn-based path
     * @param voice        the provider's voice name
     * @param tools        what the model may call, possibly empty
     * @return the frame to send first
     */
    default String session(String instructions, String voice, List<ChatModel.Tool> tools) {
        return session(new SessionConfig(instructions, voice, tools, true, List.of()));
    }

    /**
     * The opening frame, with everything the session is configured with.
     *
     * @param config who the bot is, what it may call, and who decides when a turn is over
     * @return the frame to send first
     */
    String session(SessionConfig config);

    /**
     * How a session is opened.
     *
     * @param instructions        the system prompt; operator-built, exactly as in the turn-based path
     * @param voice               the provider's voice name
     * @param tools               what the model may call, possibly empty
     * @param serviceDecidesTurns true to let the service detect the end of an utterance and answer every
     *                            one of them, false to have this plugin close turns and choose which to
     *                            answer — which is what a channel with eight people in it needs
     * @param vocabulary          words the input transcriber cannot be expected to guess, the bot's own
     *                            names among them
     * @param language            the BCP 47 tag of the language being spoken, empty when unknown
     * @param heardElsewhere      true when somebody else writes down what people say, so that the service need not:
     *                            it bills those words on top of the audio
     */
    record SessionConfig(String instructions, String voice, List<ChatModel.Tool> tools,
                         boolean serviceDecidesTurns, List<String> vocabulary, String language,
                         boolean heardElsewhere) {

        /** A session whose service writes down what it hears. */
        public SessionConfig(String instructions, String voice, List<ChatModel.Tool> tools,
                             boolean serviceDecidesTurns, List<String> vocabulary, String language) {
            this(instructions, voice, tools, serviceDecidesTurns, vocabulary, language, false);
        }

        public SessionConfig {
            tools = tools == null ? List.of() : List.copyOf(tools);
            vocabulary = vocabulary == null ? List.of() : List.copyOf(vocabulary);
            language = language == null ? "" : language.strip();
        }

        /** A session that says nothing about the language. */
        public SessionConfig(String instructions, String voice, List<ChatModel.Tool> tools,
                             boolean serviceDecidesTurns, List<String> vocabulary) {
            this(instructions, voice, tools, serviceDecidesTurns, vocabulary, "");
        }
    }

    /**
     * @return the frame that declares somebody has started talking, for a service that needs telling;
     *         empty for one that hears it for itself
     */
    default String beginTurn() {
        return "";
    }

    /**
     * Whether ending the input turn is also what makes the service answer.
     *
     * <p>The one place the two services genuinely disagree about control flow. OpenAI separates the two —
     * a commit transcribes, a {@code response.create} answers — so an utterance can be heard, written down
     * and deliberately left unanswered. Google has only the one gesture: ending the activity <em>is</em>
     * asking for an answer, so an utterance nobody addressed to the bot has to be left open instead.
     *
     * @return true when {@link #commitAudio()} answers as well as closing the turn
     */
    default boolean answersOnTurnEnd() {
        return false;
    }

    /**
     * One chunk of what somebody is saying.
     *
     * @param audio the captured audio, in any rate this plugin handles
     * @return the frame to send
     */
    String appendAudio(PcmAudio audio);

    /**
     * A whole sentence already recorded, as a turn that asks for its answer.
     *
     * @param context what the service has to know to understand it, starting with who is speaking; user
     *                content, never instructions
     * @param audio   the recording
     * @return the frames to send, in order
     */
    default List<String> spokenTurn(String context, PcmAudio audio) {
        return List.of(userText(context), beginTurn(), appendAudio(audio), commitAudio());
    }

    /**
     * Whether nothing may follow the opening frame until the service has accepted it with {@link Event.Ready}.
     *
     * @return true for a service that asks for that
     */
    default boolean waitsForSetup() {
        return false;
    }

    /**
     * @return the frame that says the speaker has finished, for a service that does not decide by itself, or
     *         an empty string for one that does
     */
    String commitAudio();

    /**
     * @return the frame that asks for an answer now, or an empty string for a service that answers on its own
     *         as soon as it has what it needs
     */
    String createResponse();

    /**
     * Stops the bot mid-sentence.
     *
     * <p>Half of what full duplex means: somebody starts talking over the bot and it stops, rather than
     * finishing its paragraph into the noise. The queued audio has to be dropped on this side as well, which
     * is {@code PcmSendHandler.clear()} and is done whether or not there is a frame to send.
     *
     * @return the frame to send, or an empty string where the service cancels by itself
     */
    String cancelResponse();

    /**
     * Says who is talking now.
     *
     * <p><strong>This is the answer to the one problem a full-duplex session creates for this plugin.</strong>
     * A session has a single input buffer, while the whole design hears each person separately — so
     * attribution would be lost the moment two people share a session. Naming the speaker as a text item
     * before their audio keeps it, at utterance granularity, which is the granularity the segmenter already
     * works in.
     *
     * <p>The name goes in a <em>user</em> item, never the instructions: a display name is chosen by its owner,
     * and the trust boundary is the same here as everywhere else in this plugin.
     *
     * @param displayName the speaker, as the others in the server see them
     * @return the frame to send
     */
    default String speakerChanged(String displayName) {
        return userText("\"" + displayName + "\" is speaking now.");
    }

    /**
     * Something a person said, as context, with no answer wanted yet.
     *
     * <p>Used for the two things a session has to be told rather than hear: who is talking now, and — when
     * the session was opened in the middle of a conversation — what was said before it existed.
     *
     * @param text the text, which is user content and never instructions
     * @return the frame to send
     */
    String userText(String text);

    /**
     * Something a person said that the bot is expected to answer.
     *
     * <p>Separate from {@link #userText} because the two services draw the line differently: one needs the
     * turn marked as finished for the model to reply at all, the other needs a {@link #createResponse()}
     * afterwards. A caller sends this and then {@code createResponse()}, and both services do the right
     * thing.
     *
     * @param text what was said
     * @return the frame to send
     */
    String userAsked(String text);

    /**
     * What the tools answered, for a whole batch of calls at once.
     *
     * <p>Takes the whole call rather than its id because the two services disagree about what identifies a
     * result: OpenAI matches on the call id, Google wants the function's name as well.
     *
     * <p><strong>Why a batch, and why a list of frames back.</strong> Google asks for several functions in
     * one {@code toolCall} and its documented contract is that the client answers "with a list of
     * FunctionResponse objects" — one {@code toolResponse} carrying all of them. Answering one at a time
     * made it treat the first reply as the end of the tool phase and speak, which is how "add me ten
     * tracks" turned into two tracks added. OpenAI is the opposite: each result is its own
     * {@code conversation.item.create}. So a dialect is handed the whole batch and says how many frames it
     * takes — one for Google, one per call for OpenAI — instead of the caller guessing.
     *
     * @param outcomes what the model asked for and what each tool found, in the order they were called
     * @return the frames to send, in order; empty when there is nothing to answer
     */
    List<String> toolResults(List<ToolOutcome> outcomes);

    /**
     * One finished tool call: what was asked, and what came back.
     *
     * @param call   what the model asked for
     * @param output what the tool found, as text
     */
    record ToolOutcome(ChatModel.ToolCall call, String output) {
    }

    /**
     * @param apiKey the configured key
     * @return the headers the handshake needs; empty for a service that authenticates in the URL
     */
    Map<String, String> headers(String apiKey);

    /**
     * @param url    the configured URL
     * @param apiKey the configured key
     * @return the URL to open, which for a service that authenticates by query parameter is not the one that
     *         was configured
     */
    String endpoint(String url, String apiKey);

    /**
     * Reads one frame from the service.
     *
     * <p>Anything not recognised becomes {@link Event.Ignored} rather than a failure: these services have
     * dozens of server events and this plugin acts on six of them, so treating the rest as errors would mean
     * a protocol that breaks every time the service gains a feature.
     *
     * @param frame the text frame as received
     * @return what happened
     */
    Event parse(String frame);

    /**
     * Reads one frame that may say several things at once.
     *
     * <p>Needed because one dialect packs a turn's audio, its transcription and the fact that the turn is
     * over into a single frame, and returning only the first of those would mean a turn that is never
     * recorded. A dialect whose frames say one thing each keeps the default.
     *
     * @param frame the text frame as received
     * @return everything that frame said, in the order it should be acted on; never empty
     */
    default List<Event> parseAll(String frame) {
        return List.of(parse(frame));
    }

    /** Something the service said, reduced to what this plugin acts on. */
    sealed interface Event {

        /** The service has accepted the opening frame and can be sent the rest. */
        record Ready() implements Event {
        }

        /**
         * What one answer was billed for, in tokens.
         *
         * @param textIn   text read, the whole session so far included
         * @param audioIn  audio heard, the whole session so far included
         * @param cached   how many of those were read from the cache, at a fraction of the price
         * @param textOut  text written, reasoning included
         * @param audioOut audio spoken
         */
        record Usage(long textIn, long audioIn, long cached, long textOut, long audioOut) implements Event {
            /** @return true when it bills nothing, as Google sends after an answer that was cut off */
            public boolean isEmpty() {
                return textIn == 0 && audioIn == 0 && cached == 0 && textOut == 0 && audioOut == 0;
            }
        }

        /** A piece of the bot's voice, ready to play. */
        record AudioDelta(PcmAudio audio) implements Event {
        }

        /** A piece of what the bot is saying, in words, which is what the memory keeps. */
        record TranscriptDelta(String text) implements Event {
        }

        /** What somebody in the channel said, as the service transcribed it, complete. */
        record HeardFromSomebody(String text) implements Event {
        }

        /**
         * A piece of what somebody is saying, while they are still saying it.
         *
         * <p>MEASURED, 2026-10-03: Google streams the input transcription in fragments — "Une", "fai", "t"
         * — exactly as it streams the output one. Treating each as a finished utterance writes one memory
         * entry per syllable, so these are accumulated and only the whole is kept.
         */
        record HeardDelta(String text) implements Event {
        }

        /** Somebody started talking: if the bot is speaking, it should stop. */
        record SpeechStarted() implements Event {
        }

        /** Somebody stopped talking; the service will answer on its own. */
        record SpeechStopped() implements Event {
        }

        /**
         * The model wants something looked up before it answers.
         *
         * <p>A list rather than one call, because Google asks for several at once and the batch boundary is
         * what decides how they are answered — see {@link RealtimeProtocol#toolResults(List)}. A dialect
         * that only ever asks for one hands over a list of one.
         */
        record ToolCalled(List<ChatModel.ToolCall> calls) implements Event {
        }

        /** The answer is finished. */
        record ResponseDone() implements Event {
        }

        /**
         * The service is about to hang up, on its own schedule rather than because anything went wrong.
         *
         * <p>Both of them do this: OpenAI ends a session at sixty minutes, Google ends an audio-only one at
         * about fifteen and says so first. Distinguished from {@link Failure} because the difference matters
         * to whoever is in the channel — one is a bug worth showing them, the other is housekeeping they
         * should never hear about.
         *
         * @param reason what the service said, for the log
         */
        record ClosingSoon(String reason) implements Event {
        }

        /**
         * Something went wrong, in words a user could be shown.
         *
         * @param message what happened
         */
        record Failure(String message) implements Event {
        }

        /**
         * A frame this plugin does not act on.
         *
         * @param type the event type, for a debug line
         */
        record Ignored(String type) implements Event {
        }
    }
}
