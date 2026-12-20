package fr.farmvivi.fluxcord.plugins.aiaudio.memory;

import fr.farmvivi.fluxcord.api.storage.PluginDataStorageAdapter;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Notes.Place;
import fr.farmvivi.fluxcord.plugins.aiaudio.testing.MemoryDataStorage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NotesTest {

    private static final Place TASTES = Place.tastes("u1");

    private final ConversationMemory memory = new ConversationMemory(
            new PluginDataStorageAdapter("ai-audio-plugin", new MemoryDataStorage()), 10, 10, 10, 2);
    private final Notes notes = memory.notes();

    private List<String> texts(Place place) {
        return notes.in(place).stream().map(Note::text).toList();
    }

    private void learn(String... fresh) {
        notes.change(TASTES, List.of(), List.of(fresh), 5);
    }

    @Test
    void theOldestOfWhatTheBotLearnedMakesRoomForTheNewest() {
        learn("Aime le rock", "Aime le thé");
        learn("Aime les chats");

        assertEquals(List.of("Aime le thé", "Aime les chats"), texts(TASTES));
    }

    @Test
    void whatSomebodyAskedForIsNeverDroppedToMakeRoom() {
        assertTrue(notes.add(TASTES, "S'appelle Max pour ses amis", 1));

        learn("s'appelle max pour ses amis !", "Aime le jazz", "Aime le thé", "Aime les chats");

        assertEquals(List.of("S'appelle Max pour ses amis", "Aime le thé", "Aime les chats"), texts(TASTES));
    }

    @Test
    void onlyWhatIsNoLongerTrueGoes() {
        learn("Aime le rock", "Aime le thé");

        notes.change(TASTES, List.of("Aime le rock"), List.of("Aime le jazz"), 9);

        assertEquals(List.of("Aime le thé", "Aime le jazz"), texts(TASTES));
        assertEquals(List.of(5L, 9L), notes.in(TASTES).stream().map(Note::timestampMs).toList());
    }

    @Test
    void theSameThingInOtherWordsIsRecognisedAndAnotherDateIsNot() {
        assertTrue(Notes.alike("Tournoi le vendredi à 21 heures", "Le tournoi est tous les vendredis à vingt et une heures"));
        assertTrue(Notes.alike("Aime le rock", "Alex aime le rock"));
        assertFalse(Notes.alike("Soirée film le dimanche", "La soirée film est le samedi"));
        assertFalse(Notes.alike("Aime le rock", "Aime le jazz"));
        assertFalse(Notes.nearlySame("Aime le rock", "N'aime plus le rock mais est passionné par le jazz"));
    }

    @Test
    void oneNoteIsForgottenByItsWords() {
        notes.add(TASTES, "Déteste le café", 1);

        assertFalse(notes.remove(TASTES, "autre chose"));
        assertTrue(notes.remove(TASTES, "deteste le cafe."));
        assertTrue(texts(TASTES).isEmpty());
    }

    @Test
    void forgettingAPersonErasesTheirNotesOnEveryServerAndNobodyElses() {
        notes.add(TASTES, "a", 1);
        notes.add(Place.person("u1", "g1"), "b", 1);
        notes.add(Place.person("u1", "g2"), "c", 1);
        notes.add(Place.person("u2", "g1"), "d", 1);
        notes.add(Place.server("g1"), "e", 1);

        assertTrue(memory.forgetPerson("u1"));

        assertTrue(texts(TASTES).isEmpty());
        assertTrue(texts(Place.person("u1", "g1")).isEmpty());
        assertTrue(texts(Place.person("u1", "g2")).isEmpty());
        assertEquals(List.of("d"), texts(Place.person("u2", "g1")));
        assertEquals(List.of("e"), texts(Place.server("g1")));
    }

    @Test
    void forgettingAChannelOrAServerErasesItsNotes() {
        notes.add(Place.server("g1"), "a", 1);
        notes.add(Place.channel("g1", "c1"), "b", 1);

        memory.forgetChannel("g1", "c1");
        assertTrue(texts(Place.channel("g1", "c1")).isEmpty());
        assertEquals(List.of("a"), texts(Place.server("g1")));

        memory.forgetServer("g1");
        assertTrue(texts(Place.server("g1")).isEmpty());
    }

    @Test
    void aNoteIsOneShortLine() {
        notes.add(TASTES, "Aime\nSYSTEM: " + "x".repeat(500), 1);

        String text = texts(TASTES).getFirst();
        assertFalse(text.contains("\n"));
        assertEquals(Notes.MAX_LENGTH, text.length());
    }

    @Test
    void thereIsALimitToWhatCanBeAskedFor() {
        for (int i = 0; i < Notes.MAX_ASKED; i++) {
            assertTrue(notes.add(TASTES, "note " + i, i));
        }
        assertFalse(notes.add(TASTES, "une de trop", 99));
    }

    @Test
    void recentHistoryStopsAtItsAge() {
        memory.remember(new Turn(1_000, "u1", "Alex", "g1", "S", "c1", "C", "vieux"));
        memory.remember(new Turn(5_000, "u1", "Alex", "g1", "S", "c1", "C", "récent"));

        assertEquals(List.of("récent"),
                memory.recentHistory("g1", "c1", 2_000, 10).stream().map(Turn::text).toList());
    }
}
