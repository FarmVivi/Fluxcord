package fr.farmvivi.fluxcord.plugins.aiaudio.memory;

import fr.farmvivi.fluxcord.api.storage.PluginDataStorageAdapter;
import fr.farmvivi.fluxcord.api.storage.ScopedStorage;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * The long-term memory: a few short sentences per place, where {@link ConversationMemory} keeps raw ones.
 *
 * <p>Four places, because not everything may travel. A person's tastes follow them from server to server;
 * whatever else is known of them stays on the server where they said it, and so does what concerns a server or
 * one of its channels. Everything about a person is stored under that person, so that forgetting them erases it
 * whatever the server.
 *
 * <p>Bounded on purpose: all of it is given to the model with every conversation.
 */
public class Notes {

    /** Longest note kept; a longer one is a transcript and not a note. */
    public static final int MAX_LENGTH = 200;
    /** Most notes somebody may ask for in one place. Those are never dropped to make room, hence a limit. */
    public static final int MAX_ASKED = 20;

    private static final String NAMESPACE = "notes";

    private static final Logger logger = LoggerFactory.getLogger(Notes.class);

    private final PluginDataStorageAdapter storage;
    private final int learnedPerPlace;

    /**
     * @param storage         the plugin's namespaced storage
     * @param learnedPerPlace how many notes the bot may keep by itself in one place, 0 to keep no note at all
     */
    Notes(PluginDataStorageAdapter storage, int learnedPerPlace) {
        this.storage = storage;
        this.learnedPerPlace = Math.max(0, learnedPerPlace);
    }

    /**
     * Where a note belongs, which is also where it may be read.
     *
     * @param kind      which of the four
     * @param userId    the person, for the two that concern one
     * @param guildId   the server, for all but the tastes
     * @param channelId the voice channel, for the last one
     */
    public record Place(Kind kind, String userId, String guildId, String channelId) {

        /** The four kinds of places. */
        public enum Kind { TASTES, PERSON, SERVER, CHANNEL }

        /** What a person likes and how to speak to them, on every server. */
        public static Place tastes(String userId) {
            return new Place(Kind.TASTES, userId, null, null);
        }

        /** What is known of a person on one server, and stays there. */
        public static Place person(String userId, String guildId) {
            return new Place(Kind.PERSON, userId, guildId, null);
        }

        public static Place server(String guildId) {
            return new Place(Kind.SERVER, null, guildId, null);
        }

        public static Place channel(String guildId, String channelId) {
            return new Place(Kind.CHANNEL, null, guildId, channelId);
        }
    }

    /** @return true when no note is kept */
    public boolean isDisabled() {
        return learnedPerPlace == 0;
    }

    /** @return how many notes the bot may keep by itself in one place */
    public int learnedPerPlace() {
        return learnedPerPlace;
    }

    /**
     * @param place where to look
     * @return the notes kept there, oldest first
     */
    public List<Note> in(Place place) {
        if (isDisabled()) {
            return List.of();
        }
        List<Note> notes = new ArrayList<>();
        try {
            ScopedStorage scope = scope(place);
            scope.getKeys().stream().sorted(Comparator.naturalOrder())
                    .forEach(key -> scope.get(key, Note.class).ifPresent(notes::add));
        } catch (RuntimeException e) {
            logger.warn("Could not read the notes: {}", e.getMessage());
            return List.of();
        }
        return notes;
    }

    /**
     * Keeps a note somebody asked for.
     *
     * @return false when there is nothing to keep, or no room left for it
     */
    public synchronized boolean add(Place place, String text, long nowMs) {
        String clean = clean(text);
        if (isDisabled() || clean.isEmpty()) {
            return false;
        }
        List<Note> existing = in(place);
        if (existing.stream().anyMatch(note -> note.asked() && same(note.text(), clean))) {
            return true;
        }
        if (existing.stream().filter(Note::asked).count() >= MAX_ASKED) {
            return false;
        }
        List<Note> updated = new ArrayList<>(existing.stream().filter(note -> !same(note.text(), clean)).toList());
        updated.add(new Note(nowMs, clean, true));
        write(place, updated);
        return true;
    }

    /**
     * Forgets one note, found by its words.
     *
     * @return false when no note there says that
     */
    public synchronized boolean remove(Place place, String text) {
        List<Note> existing = in(place);
        List<Note> left = existing.stream().filter(note -> !same(note.text(), text)).toList();
        if (left.size() == existing.size()) {
            return false;
        }
        write(place, left);
        return true;
    }

    /**
     * Applies what a conversation changed. A note nobody spoke of stays.
     *
     * <p>When there are too many, the oldest the bot picked up by itself goes first, and never one that somebody
     * asked for.
     *
     * @param gone  the notes that are no longer true, with their exact words
     * @param fresh what to add
     */
    public synchronized void change(Place place, List<String> gone, List<String> fresh, long nowMs) {
        List<Note> existing = in(place);
        List<Note> updated = new ArrayList<>(existing.stream().filter(note -> !gone.contains(note.text())).toList());
        for (String text : fresh) {
            String clean = clean(text);
            if (!clean.isEmpty() && updated.stream().noneMatch(note -> same(note.text(), clean))) {
                updated.add(new Note(nowMs, clean, false));
            }
        }
        long learned = updated.stream().filter(note -> !note.asked()).count();
        for (var each = updated.iterator(); learned > learnedPerPlace && each.hasNext(); ) {
            if (!each.next().asked()) {
                each.remove();
                learned--;
            }
        }
        if (!updated.equals(existing)) {
            write(place, updated);
        }
    }

    /** Forgets everything about a person, on every server. */
    boolean forgetPerson(String userId) {
        return storage.getUserStorage(userId).namespaced(NAMESPACE).clear();
    }

    /** Forgets what was noted about one place. */
    boolean forget(Place place) {
        return scope(place).clear();
    }

    /** Whether two notes say the same thing, give or take their case, accents and punctuation. */
    public static boolean same(String one, String other) {
        return key(one).equals(key(other));
    }

    /** Whether the shorter of the two says little that the other does not: "Likes rock" and "Alex likes rock". */
    public static boolean alike(String one, String other) {
        Set<String> a = words(one);
        Set<String> b = words(other);
        return inCommon(a, b) >= ALIKE * Math.min(a.size(), b.size()) && !a.isEmpty() && !b.isEmpty();
    }

    /** Whether neither says much that the other does not. */
    static boolean nearlySame(String one, String other) {
        Set<String> a = words(one);
        Set<String> b = words(other);
        return inCommon(a, b) >= ALIKE * Math.max(a.size(), b.size()) && !a.isEmpty() && !b.isEmpty();
    }

    /** Two dates for one event share less than this, two ways of writing the same date share more. */
    private static final double ALIKE = 0.7;

    private static long inCommon(Set<String> a, Set<String> b) {
        return a.stream().filter(b::contains).count();
    }

    /** The words that carry the meaning, cut short so that a plural or a feminine is still the same word. */
    private static Set<String> words(String text) {
        Set<String> words = new LinkedHashSet<>();
        for (String word : key(text).split(" ")) {
            if (word.length() > 2 || word.chars().anyMatch(Character::isDigit)) {
                words.add(word.length() > 6 ? word.substring(0, 6) : word);
            }
        }
        return words;
    }

    private static String key(String text) {
        return text == null ? "" : java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
                .toLowerCase(Locale.ROOT).replaceAll("\\p{M}+", "").replaceAll("[^\\p{L}\\p{N}]+", " ").strip();
    }

    /** One line, and short: a line break in somebody's words could pass for a line of ours. */
    private static String clean(String text) {
        String line = text == null ? "" : text.replaceAll("\\s+", " ").strip();
        return line.length() > MAX_LENGTH ? line.substring(0, MAX_LENGTH).strip() : line;
    }

    /** One key per note, numbered: a list of records would come back from the storage as raw maps. */
    private void write(Place place, List<Note> notes) {
        try {
            ScopedStorage scope = scope(place);
            scope.clear();
            for (int i = 0; i < notes.size(); i++) {
                scope.set(String.format(Locale.ROOT, "%03d", i), notes.get(i));
            }
        } catch (RuntimeException e) {
            logger.warn("Could not write the notes: {}", e.getMessage());
        }
    }

    private ScopedStorage scope(Place place) {
        return switch (place.kind()) {
            case TASTES -> storage.getUserStorage(place.userId()).namespaced(NAMESPACE + ".tastes");
            case PERSON -> storage.getUserStorage(place.userId()).namespaced(NAMESPACE + ".on." + place.guildId());
            case SERVER -> storage.getGuildStorage(place.guildId()).namespaced(NAMESPACE + ".server");
            case CHANNEL -> storage.getGuildStorage(place.guildId())
                    .namespaced(NAMESPACE + ".channel." + place.channelId());
        };
    }
}
