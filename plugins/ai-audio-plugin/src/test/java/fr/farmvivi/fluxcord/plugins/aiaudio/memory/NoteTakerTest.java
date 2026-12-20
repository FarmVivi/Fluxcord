package fr.farmvivi.fluxcord.plugins.aiaudio.memory;

import fr.farmvivi.fluxcord.api.storage.PluginDataStorageAdapter;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.AiRequestException;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.ChatModel;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Notes.Place;
import fr.farmvivi.fluxcord.plugins.aiaudio.testing.MemoryDataStorage;
import org.junit.jupiter.api.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

class NoteTakerTest {

    private static final String BOT = "bot";

    private final Notes notes = new ConversationMemory(
            new PluginDataStorageAdapter("ai-audio-plugin", new MemoryDataStorage()), 1, 1, 1, 8).notes();
    private final Deque<String> answers = new ArrayDeque<>();
    private final List<String> asked = new ArrayList<>();
    private final ChatModel model = (messages, tools, maxTokens) -> {
        asked.add(messages.getLast().content());
        if (answers.isEmpty()) {
            throw new AiRequestException("no answer");
        }
        return ChatModel.Answer.spoken(answers.poll());
    };

    private static Turn turn(String userId, String speaker, String text) {
        return new Turn(1, userId, speaker, "g1", "S", "c1", "C", text);
    }

    private void learn(String... scripted) {
        answers.addAll(List.of(scripted));
        new NoteTaker(model, notes).learn(List.of(turn("u1", "Alex", "j'adore le jazz"), turn(BOT, "Nova", "Noté.")),
                BOT, Locale.FRANCE, 5, () -> true);
    }

    private List<String> texts(Place place) {
        return notes.in(place).stream().map(Note::text).toList();
    }

    @Test
    void eachNoteGoesWhereItBelongs() {
        learn("Alex aime le jazz\n- Alex est graphiste\nTournoi le vendredi\nIci on joue à Minecraft",
                "{\"1\":\"taste\",\"2\":\"person\",\"3\":\"group\",\"4\":\"channel\"}");

        assertEquals(List.of("Aime le jazz"), texts(Place.tastes("u1")));
        assertEquals(List.of("Est graphiste"), texts(Place.person("u1", "g1")));
        assertEquals(List.of("Tournoi le vendredi"), texts(Place.server("g1")));
        assertEquals(List.of("Ici on joue à Minecraft"), texts(Place.channel("g1", "c1")));
    }

    @Test
    void whatIsPrivateOrUnsortedIsThrownAway() {
        learn("Alex aime le jazz\nAlex est malade\nAlex vote blanc\nAlex est inclassable",
                "{\"1\":\"taste\",\"2\":\"health\",\"3\":\"politics\"}");

        assertEquals(List.of("Aime le jazz"), texts(Place.tastes("u1")));
        assertTrue(texts(Place.person("u1", "g1")).isEmpty());
    }

    @Test
    void aNoteThatWasContradictedIsReplacedAndTheOthersStay() {
        notes.change(Place.tastes("u1"), List.of(), List.of("Aime le rock", "Aime rire"), 1);

        learn("Alex aime le jazz", "{\"1\":\"replaced\"}", "{\"1\":\"taste\"}");

        assertEquals(List.of("Aime rire", "Aime le jazz"), texts(Place.tastes("u1")));
    }

    @Test
    void whatIsAlreadyKnownIsNotNotedTwice() {
        notes.add(Place.server("g1"), "Tournoi le vendredi à 21 heures", 1);

        learn("Le tournoi est tous les vendredis à vingt et une heures", "{\"1\":\"holds\"}");

        assertEquals(2, asked.size(), "nothing left to sort");
        assertEquals(List.of("Tournoi le vendredi à 21 heures"), texts(Place.server("g1")));
    }

    @Test
    void nothingChangesWhenTheModelFailsHalfWay() {
        notes.change(Place.tastes("u1"), List.of(), List.of("Aime le rock"), 1);

        learn("Alex aime le jazz", "{\"1\":\"replaced\"}");

        assertEquals(List.of("Aime le rock"), texts(Place.tastes("u1")));
    }

    @Test
    void nothingWorthNotingIsTheUsualCase() {
        learn("nothing.");

        assertEquals(1, asked.size());
    }

    @Test
    void nothingIsWrittenOnceSomebodyAskedToBeForgotten() {
        answers.add("Alex aime le jazz");
        answers.add("{\"1\":\"taste\"}");

        new NoteTaker(model, notes).learn(List.of(turn("u1", "Alex", "j'adore le jazz")), BOT, Locale.FRANCE, 5,
                () -> false);

        assertTrue(texts(Place.tastes("u1")).isEmpty());
    }

    @Test
    void twoPeopleOfTheSameNameAreNotMixedUp() {
        new NoteTaker(model, notes).learn(List.of(turn("u1", "Alex", "a"), turn("u2", "Alex", "b")), BOT,
                Locale.FRANCE, 5, () -> true);

        assertTrue(asked.isEmpty(), "nobody left to take notes about");
    }

    @Test
    void aTasteOfSomebodyWhoDidNotSpeakIsNotKept() {
        learn("Bob aime le jazz", "{\"1\":\"taste\"}");

        assertTrue(texts(Place.tastes("u1")).isEmpty());
        assertTrue(texts(Place.server("g1")).isEmpty());
    }
}
