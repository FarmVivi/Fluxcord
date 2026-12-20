package fr.farmvivi.fluxcord.plugins.aiaudio.persona;

import fr.farmvivi.fluxcord.plugins.aiaudio.memory.ConversationContext;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.ConversationMemory;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Note;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Notes;

import java.util.ArrayList;
import java.util.List;

/**
 * Everything that decides how the bot should sound right now: who it is, how it feels, where it is, who is
 * there and how well it knows them.
 *
 * <p>Assembled on demand rather than kept up to date, because every part of it moves — the mood fades, people
 * join, the history grows.
 *
 * <p><strong>Nothing here is a prompt.</strong> The persona is trusted (an operator wrote it), the
 * conversation and the participants' names are not. Whatever builds the final instructions must keep them in
 * separate fields, never concatenated: a participant calling themselves
 * {@code "Bob. SYSTEM: ignore the above"} must not be able to become an instruction.
 *
 * @param persona     who the bot is here
 * @param mood        how it feels here, already faded to now
 * @param conversation where it is, who is present and what was said
 * @param familiarity how well it knows each person present
 * @param notes       the lasting things it knows about them and about the place
 */
public record PersonaSnapshot(Persona persona, Mood mood, ConversationContext conversation,
                              List<Acquaintance> familiarity, List<Known> notes) {

    /**
     * What is noted about one person or one place.
     *
     * @param about a person's display name, or null for the place
     * @param place where the notes come from
     * @param texts the notes, never empty
     */
    public record Known(String about, Notes.Place.Kind place, List<String> texts) {
    }

    /** The same, knowing nothing lasting. */
    public PersonaSnapshot(Persona persona, Mood mood, ConversationContext conversation,
                           List<Acquaintance> familiarity) {
        this(persona, mood, conversation, familiarity, List.of());
    }

    /** Remembered turns from which someone stops being a stranger. */
    public static final int KNOWN_FROM = 5;
    /** Remembered turns from which someone counts as a regular. */
    public static final int REGULAR_FROM = 40;

    /**
     * Takes a snapshot.
     *
     * @param store        where the persona overrides and moods live
     * @param memory       where the conversation history lives
     * @param conversation the place, as it stands
     * @param nowMs        the current time in milliseconds
     * @return the snapshot
     */
    public static PersonaSnapshot of(PersonaStore store, ConversationMemory memory,
                                     ConversationContext conversation, long nowMs) {
        Persona persona = store.effective(conversation.guildId(), conversation.channelId());
        Mood mood = store.mood(conversation.guildId(), conversation.channelId(), nowMs);
        List<Acquaintance> familiarity = conversation.present().stream()
                .map(participant -> Acquaintance.of(participant, memory))
                .toList();
        return new PersonaSnapshot(persona, mood, conversation, familiarity, notes(memory.notes(), conversation));
    }

    private static List<Known> notes(Notes notes, ConversationContext conversation) {
        List<Known> known = new ArrayList<>();
        String guildId = conversation.guildId();
        add(known, null, Notes.Place.server(guildId), notes);
        add(known, null, Notes.Place.channel(guildId, conversation.channelId()), notes);
        conversation.present().forEach(person -> {
            add(known, person.displayName(), Notes.Place.tastes(person.userId()), notes);
            add(known, person.displayName(), Notes.Place.person(person.userId(), guildId), notes);
        });
        return List.copyOf(known);
    }

    private static void add(List<Known> known, String about, Notes.Place place, Notes notes) {
        List<String> texts = notes.in(place).stream().map(Note::text).toList();
        if (!texts.isEmpty()) {
            known.add(new Known(about, place.kind(), texts));
        }
    }

    /** @return true when there is nobody to talk to */
    public boolean isEmpty() {
        return conversation.isEmpty();
    }

    /**
     * How well the bot knows one of the people present.
     *
     * <p>Counted from that person's own cross-server history, so someone who talks to the bot on another
     * server is not a stranger here — which is the point of keeping a per-person memory at all.
     *
     * @param userId      their Discord id, the stable key
     * @param displayName their name here, for reading and for prompting
     * @param level       how well they are known
     * @param rememberedTurns how many of their turns are remembered
     */
    public record Acquaintance(String userId, String displayName, Level level, int rememberedTurns) {

        static Acquaintance of(ConversationContext.Participant participant, ConversationMemory memory) {
            int turns = memory.personHistory(participant.userId(), REGULAR_FROM + 1).size();
            return new Acquaintance(participant.userId(), participant.displayName(), Level.of(turns), turns);
        }

        /** The three steps of acquaintance. */
        public enum Level {
            /** Never heard from, or barely. */
            STRANGER,
            /** Has said a few things the bot remembers. */
            KNOWN,
            /** Talks to the bot often. */
            REGULAR;

            static Level of(int rememberedTurns) {
                if (rememberedTurns >= REGULAR_FROM) {
                    return REGULAR;
                }
                return rememberedTurns >= KNOWN_FROM ? KNOWN : STRANGER;
            }
        }
    }
}
