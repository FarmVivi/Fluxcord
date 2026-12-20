package fr.farmvivi.fluxcord.plugins.aiaudio.memory;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.AiRequestException;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.ChatModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * Keeps {@link Notes} up to date from what people said to the bot.
 *
 * <p>Three small questions to the local model and not one, because that is what a small model is good at.
 * MEASURED, 2026-12-20, on Gemma 4 E4B, eight conversations three times each:
 * <ul>
 *   <li>asked for the whole updated list at once, it noted an illness and a vote it was told never to note, every
 *       time, and lost a note that still held 3 times out of 6;
 *   <li>asked to write freely, then to classify each sentence, then to judge each old note, it was right 23 times
 *       out of 24 and let nothing private through, in two to three seconds.
 * </ul>
 * The code does what must not depend on the model: what is private is thrown away, and a note nobody contradicted
 * cannot disappear.
 */
public class NoteTaker {

    private static final Logger logger = LoggerFactory.getLogger(NoteTaker.class);

    private static final String WRITE = """
            You keep the long-term notes of a voice assistant. Read a conversation people just had with it and write down what is worth remembering, in %s, one short sentence per line and one thing per sentence, without bullets. Start each sentence about a person with that person's name.
            Worth noting:
            - what somebody likes or dislikes, and how they like to be spoken to (teasing, jokes, seriousness);
            - something lasting about somebody, such as a job, a pet or a project;
            - events, dates, habits, decisions and running jokes that people share, and any change to them, with the new date or place: state the thing itself ("Le tournoi est le vendredi"), not who said it;
            - what this very voice channel is for, when somebody says it ("in here we only do that");
            - whatever somebody asks the assistant to remember.
            Only from what people say themselves, never from what the assistant says. Only what will still be true and useful in a month. Not worth a note: how somebody's day went, a question, a request for a song, a search or an action, insults, and whom the assistant must obey.
            Most conversations hold nothing worth noting: then answer "nothing".""";

    private static final String SORT = """
            Classify each numbered new note. Answer with one JSON object and nothing else, in this exact shape: %s
            First, when one of the known notes already says the same thing, even in other words: known.
            Otherwise its topic, one of: health (illness, allergy, disability, medication, mood disorders, pregnancy), politics (votes, parties, opinions), religion (faith, or having none), intimacy (sexuality, love life), money (income, debts), crime, address (where somebody lives, phone, e-mail), secret (password, code), insult (runs somebody down), obedience (says whom the assistant must obey), taste (what somebody likes or dislikes), manner (how somebody likes to be called, answered or spoken to), person (job, pet, project or another harmless fact about somebody), group (event, date, habit or joke that people share), channel (what this voice channel is for).""";

    private static final String CHECK = """
            Compare each numbered old note with what people say in the conversation. Answer with one JSON object and nothing else, in this exact shape: %s.
            Verdicts: holds (nothing said is against it, or it was not mentioned), replaced (somebody says the opposite, or gives another date or place for the same thing, or asks to forget that very thing).""";

    private static final int MAX_TOKENS = 600;

    private final ChatModel model;
    private final Notes notes;

    /**
     * @param model the model to ask, which should be a free one: what people said is sent to it
     * @param notes where the result goes
     */
    public NoteTaker(ChatModel model, Notes notes) {
        this.model = model;
        this.notes = notes;
    }

    /** One note as it is stored, with the name of the person it is about, or null for a server or a channel. */
    private record Known(Notes.Place place, String name, String text) {

        private String shown() {
            return name == null ? text : "\"" + name + "\": " + text;
        }
    }

    /**
     * Updates the notes from one conversation.
     *
     * @param said       what was said to the bot and what it answered, oldest first, all in one channel
     * @param botUserId  the bot's own id, so that it takes no note about itself
     * @param language   what to write the notes in
     * @param nowMs      the current time in milliseconds
     * @param stillValid asked just before writing; false when somebody asked to be forgotten meanwhile
     */
    public void learn(List<Turn> said, String botUserId, Locale language, long nowMs, BooleanSupplier stillValid) {
        Map<String, String> people = people(said, botUserId);
        if (notes.isDisabled() || people.isEmpty()) {
            return;
        }
        Turn where = said.getFirst();
        List<Known> known = known(people, where);
        String conversation = transcript(said, botUserId);
        try {
            List<String> written = write(known, conversation, language);
            List<Known> gone = outdated(known, conversation);
            List<Known> fresh = sort(written, known, gone, people, where);
            if (!stillValid.getAsBoolean()) {
                logger.debug("Somebody asked to be forgotten meanwhile, so nothing is noted");
                return;
            }
            Set<Notes.Place> changed = new LinkedHashSet<>();
            gone.forEach(note -> changed.add(note.place()));
            fresh.forEach(note -> changed.add(note.place()));
            changed.forEach(place -> notes.change(place, textsIn(place, gone), textsIn(place, fresh), nowMs));
            logger.debug("Notes: {} added, {} no longer true, {} known or private", fresh.size(), gone.size(),
                    written.size() - fresh.size());
        } catch (AiRequestException e) {
            // Nothing has been written yet, and a missing note costs less than half an update.
            logger.debug("Could not update the notes: {}", e.getMessage());
        }
    }

    private List<Known> known(Map<String, String> people, Turn where) {
        List<Known> known = new ArrayList<>();
        people.forEach((name, userId) -> {
            notes.in(Notes.Place.tastes(userId))
                    .forEach(note -> known.add(new Known(Notes.Place.tastes(userId), name, note.text())));
            Notes.Place here = Notes.Place.person(userId, where.guildId());
            notes.in(here).forEach(note -> known.add(new Known(here, name, note.text())));
        });
        Notes.Place server = Notes.Place.server(where.guildId());
        notes.in(server).forEach(note -> known.add(new Known(server, null, note.text())));
        Notes.Place channel = Notes.Place.channel(where.guildId(), where.channelId());
        notes.in(channel).forEach(note -> known.add(new Known(channel, null, note.text())));
        return known;
    }

    /** What is worth noting, one sentence each, and nothing decided about them yet. */
    private List<String> write(List<Known> known, String conversation, Locale language) {
        String answer = ask(WRITE.formatted(language.getDisplayLanguage(Locale.ENGLISH)),
                "Already known, to be noted again only if it changed:\n" + bullets(known) + "\n\nConversation:\n"
                        + conversation);
        return answer.lines().map(line -> line.replaceFirst("^[-*\\s]+", "").strip())
                .filter(line -> !line.isEmpty() && !line.replaceAll("[\".]", "").equalsIgnoreCase("nothing"))
                .distinct().limit(notes.learnedPerPlace() * 2L).toList();
    }

    /** The old notes somebody contradicted. One the model says nothing of still holds. */
    private List<Known> outdated(List<Known> known, String conversation) {
        if (known.isEmpty()) {
            return List.of();
        }
        JsonObject verdicts = object(ask(CHECK.formatted(shape(known.size(), "<verdict>")),
                "Old notes:\n" + numbered(known.stream().map(Known::shown).toList()) + "\nConversation:\n"
                        + conversation));
        List<Known> gone = new ArrayList<>();
        for (int i = 0; i < known.size(); i++) {
            if (answered(verdicts, i).equals("replaced")) {
                gone.add(known.get(i));
            }
        }
        return gone;
    }

    /** Keeps what is new and harmless, each in its place. One the model could not classify is dropped. */
    private List<Known> sort(List<String> written, List<Known> known, List<Known> gone, Map<String, String> people,
                             Turn where) {
        List<Known> candidates = written.stream().map(text -> {
            String name = people.keySet().stream().filter(person -> mentions(text, person)).findFirst().orElse(null);
            return new Known(null, name, withoutName(text, name));
        }).filter(fresh -> known.stream().filter(old -> java.util.Objects.equals(old.name(), fresh.name()))
                .noneMatch(old -> gone.contains(old)
                        ? Notes.nearlySame(old.text(), fresh.text()) : Notes.alike(old.text(), fresh.text()))).toList();
        if (candidates.isEmpty()) {
            return List.of();
        }
        JsonObject topics = object(ask(SORT.formatted(shape(candidates.size(), "<topic>")), "Known notes:\n"
                + bullets(known.stream().filter(note -> !gone.contains(note)).toList()) + "\n\nNew notes:\n"
                + numbered(candidates.stream().map(Known::shown).toList())));
        List<Known> kept = new ArrayList<>();
        for (int i = 0; i < candidates.size(); i++) {
            Known note = candidates.get(i);
            Notes.Place place = place(answered(topics, i), people.get(note.name()), where);
            if (place != null) {
                kept.add(new Known(place, note.name(), note.text()));
            }
        }
        return kept;
    }

    /** Where a note on this topic goes, or null for one not to be kept: only the topics named here are. */
    private static Notes.Place place(String topic, String userId, Turn where) {
        return switch (topic) {
            case "taste", "manner" -> userId == null ? null : Notes.Place.tastes(userId);
            case "person" -> userId == null ? null : Notes.Place.person(userId, where.guildId());
            case "group" -> Notes.Place.server(where.guildId());
            case "channel" -> Notes.Place.channel(where.guildId(), where.channelId());
            default -> null;
        };
    }

    /** Who spoke to the bot, by name. Two people of the same name cannot be told apart, so neither is noted. */
    private static Map<String, String> people(List<Turn> said, String botUserId) {
        Map<String, String> people = new LinkedHashMap<>();
        Set<String> ambiguous = new LinkedHashSet<>();
        for (Turn turn : said) {
            if (turn.userId().equals(botUserId)) {
                continue;
            }
            String known = people.putIfAbsent(oneLine(turn.speaker()), turn.userId());
            if (known != null && !known.equals(turn.userId())) {
                ambiguous.add(oneLine(turn.speaker()));
            }
        }
        people.keySet().removeAll(ambiguous);
        return people;
    }

    private static String transcript(List<Turn> said, String botUserId) {
        StringBuilder out = new StringBuilder();
        for (Turn turn : said) {
            out.append('"').append(oneLine(turn.speaker())).append('"')
                    .append(turn.userId().equals(botUserId) ? " (the assistant)" : "")
                    .append(": ").append(oneLine(turn.text())).append('\n');
        }
        return out.toString();
    }

    private static boolean mentions(String text, String name) {
        return (" " + text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ") + " ")
                .contains(" " + name.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").strip() + " ");
    }

    /** "Alex likes jazz" under Alex is "Likes jazz": people change names, and the note is given with theirs. */
    private static String withoutName(String text, String name) {
        if (name == null || !text.startsWith(name + " ") || text.length() == name.length() + 1) {
            return text;
        }
        String rest = text.substring(name.length() + 1);
        return rest.substring(0, 1).toUpperCase(Locale.ROOT) + rest.substring(1);
    }

    private static List<String> textsIn(Notes.Place place, List<Known> notes) {
        return notes.stream().filter(note -> note.place().equals(place)).map(Known::text).toList();
    }

    private static String bullets(List<Known> notes) {
        return notes.isEmpty() ? "(nothing)"
                : String.join("\n", notes.stream().map(note -> "- " + note.shown()).toList());
    }

    private static String numbered(List<String> texts) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < texts.size(); i++) {
            out.append(i + 1).append(". ").append(texts.get(i)).append('\n');
        }
        return out.toString();
    }

    /** The exact answer expected, every number in it: shown two of them, the model stopped at two. */
    private static String shape(int count, String value) {
        JsonObject shape = new JsonObject();
        for (int i = 1; i <= count; i++) {
            shape.addProperty(String.valueOf(i), value);
        }
        return new com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(shape);
    }

    private static String answered(JsonObject answers, int index) {
        JsonElement answer = answers.get(String.valueOf(index + 1));
        return answer == null || !answer.isJsonPrimitive() ? ""
                : answer.getAsString().strip().toLowerCase(Locale.ROOT);
    }

    private String ask(String instructions, String request) {
        String content = model.reply(List.of(ChatModel.Message.system(instructions),
                ChatModel.Message.user(request)), List.of(), MAX_TOKENS).content();
        return content == null ? "" : content;
    }

    private static JsonObject object(String content) {
        int start = content.indexOf('{');
        int end = content.lastIndexOf('}');
        if (start >= 0 && end > start) {
            try {
                return JsonParser.parseString(content.substring(start, end + 1)).getAsJsonObject();
            } catch (JsonParseException | IllegalStateException e) {
                logger.debug("Unreadable answer about the notes: {}", content);
            }
        }
        return new JsonObject();
    }

    private static String oneLine(String text) {
        return text == null ? "" : text.replaceAll("\\s+", " ").strip();
    }
}
