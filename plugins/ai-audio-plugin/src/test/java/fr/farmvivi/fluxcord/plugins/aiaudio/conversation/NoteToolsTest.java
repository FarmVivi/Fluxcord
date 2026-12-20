package fr.farmvivi.fluxcord.plugins.aiaudio.conversation;

import fr.farmvivi.fluxcord.api.storage.PluginDataStorageAdapter;
import fr.farmvivi.fluxcord.plugins.aiaudio.ai.ChatModel;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.ConversationMemory;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Note;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Notes;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Notes.Place;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn;
import fr.farmvivi.fluxcord.plugins.aiaudio.testing.MemoryDataStorage;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class NoteToolsTest {

    private static final Turn ASKER = new Turn(1, "u1", "Alex", "g1", "S", "c1", "C", "");

    private final Notes notes = notes(8);
    private final NoteTools tools = new NoteTools(notes);

    private static Notes notes(int perPlace) {
        return new ConversationMemory(new PluginDataStorageAdapter("ai-audio-plugin", new MemoryDataStorage()),
                1, 1, 1, perPlace).notes();
    }

    private String run(String tool, String arguments, Turn asker) {
        return tools.execute(new ChatModel.ToolCall("c", tool, arguments), null, 5, asker);
    }

    private List<String> texts(Place place) {
        return notes.in(place).stream().map(Note::text).toList();
    }

    @Test
    void eachKindOfNoteIsKeptInItsPlace() {
        run(NoteTools.REMEMBER, "{\"note\":\"a\",\"about\":\"speaker_taste\"}", ASKER);
        run(NoteTools.REMEMBER, "{\"note\":\"b\",\"about\":\"speaker\"}", ASKER);
        run(NoteTools.REMEMBER, "{\"note\":\"c\",\"about\":\"group\"}", ASKER);
        run(NoteTools.REMEMBER, "{\"note\":\"d\",\"about\":\"channel\"}", ASKER);

        assertEquals(List.of("a"), texts(Place.tastes("u1")));
        assertEquals(List.of("b"), texts(Place.person("u1", "g1")));
        assertEquals(List.of("c"), texts(Place.server("g1")));
        assertEquals(List.of("d"), texts(Place.channel("g1", "c1")));
    }

    @Test
    void anUnknownPlaceIsRefusedWithTheRightOnes() {
        String answer = run(NoteTools.REMEMBER, "{\"note\":\"a\",\"about\":\"Bob\"}", ASKER);

        assertTrue(answer.contains("group, speaker_taste, speaker, channel"), answer);
        assertTrue(answer.contains("Nothing was kept"), answer);
    }

    @Test
    void nobodyMayForgetWhatIsKnownOfSomebodyElse() {
        notes.add(Place.tastes("u2"), "Aime le jazz", 1);

        String answer = run(NoteTools.FORGET, "{\"note\":\"Aime le jazz\"}", ASKER);

        assertTrue(answer.contains("Nothing was erased"), answer);
        assertEquals(List.of("Aime le jazz"), texts(Place.tastes("u2")));
    }

    @Test
    void aNoteThatDoesNotMatchIsAnsweredWithTheOnesThereAre() {
        notes.add(Place.server("g1"), "Tournoi le vendredi", 1);

        String answer = run(NoteTools.FORGET, "{\"note\":\"la soirée\"}", ASKER);
        assertTrue(answer.contains("Tournoi le vendredi") && answer.contains("Nothing was erased"), answer);
        assertTrue(run(NoteTools.FORGET, "{\"note\":\"Alex a un tournoi le vendredi\"}", ASKER).startsWith("Erased"));
        assertTrue(texts(Place.server("g1")).isEmpty());
    }

    @Test
    void wordsThatFitTwoNotesEraseNeither() {
        notes.add(Place.tastes("u1"), "Aime le rock", 1);
        notes.add(Place.tastes("u1"), "Aime le jazz", 1);

        assertTrue(run(NoteTools.FORGET, "{\"note\":\"aime\"}", ASKER).contains("Nothing was erased"));
        assertEquals(2, texts(Place.tastes("u1")).size());
    }

    @Test
    void wrongCallsAreAnsweredAndNotThrown() {
        assertTrue(run(NoteTools.REMEMBER, null, ASKER).contains("Nothing was changed"));
        assertTrue(run(NoteTools.REMEMBER, "not json", ASKER).contains("Nothing was changed"));
        assertTrue(run(NoteTools.REMEMBER, "{\"note\":\"a\",\"about\":\"speaker\"}", null).contains("nothing was changed"));
    }

    @Test
    void theToolsAreNotOfferedWhenNoNoteIsKept() {
        assertTrue(new NoteTools(notes(0)).declarations().isEmpty());
        assertEquals(2, tools.declarations().size());
    }
}
