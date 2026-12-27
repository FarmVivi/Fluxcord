package fr.farmvivi.fluxcord.plugins.music.util;

import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TrackTextTest {

    @Test
    void aShortTrackIsLinkedAndAnAddressTooLongIsLeftOut() {
        assertEquals("[Title](https://x.test/1)", TrackText.link("Title", "https://x.test/1"));
        assertEquals("Title", TrackText.link("Title", "https://x.test/" + "a".repeat(200)));
        assertEquals("?", TrackText.link(null, null));
    }

    @Test
    void cuttingNeverLeavesHalfAnEmoji() {
        assertEquals("abcdef", TrackText.cut("abcdef", 6));
        assertEquals("ab...", TrackText.cut("abcdef", 5));
        assertEquals("a...", TrackText.cut("a\uD83D\uDE00bcdef", 5));
    }

    @Test
    void theLongestLinesPossibleFitInTheLimits() {
        String line = "10. " + TrackText.link("t".repeat(500), "u".repeat(150)) + " - 10:00:00";
        List<String> fields = TrackText.fields(Collections.nCopies(10, line));

        assertTrue(fields.stream().allMatch(field -> field.length() <= 1024), fields.toString());
        assertEquals(10, fields.stream().mapToLong(field -> field.lines().count()).sum());
        assertTrue(15 * (line.length() + 2) < 4096, "what /playlist show puts in a description");
    }

    @Test
    void onlyWholeLinesAreCountedAsFitting() {
        assertEquals(2, TrackText.fitting(List.of("abcd", "abcd", "abcd"), 12));
        assertEquals(3, TrackText.fitting(List.of("abcd", "abcd", "abcd"), 15));
    }
}
