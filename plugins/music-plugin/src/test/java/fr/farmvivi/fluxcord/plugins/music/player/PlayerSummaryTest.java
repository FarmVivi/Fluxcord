package fr.farmvivi.fluxcord.plugins.music.player;

import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import com.sedmelluq.discord.lavaplayer.track.AudioTrackInfo;
import fr.farmvivi.fluxcord.api.language.PluginLanguageAdapter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The line an assistant reads before it runs a music command: short, and true. */
class PlayerSummaryTest {

    private final MusicPlayer player = mock(MusicPlayer.class);
    private final TrackScheduler scheduler = mock(TrackScheduler.class);
    private final PluginLanguageAdapter lang = mock(PluginLanguageAdapter.class);

    @BeforeEach
    void setUp() {
        when(player.getTrackScheduler()).thenReturn(scheduler);
        when(player.getVolume()).thenReturn(10);
        when(scheduler.getQueue()).thenReturn(List.of());
        when(lang.getString(anyString())).thenAnswer(i -> i.getArgument(0));
        when(lang.getString(anyString(), any(Object[].class))).thenAnswer(i -> i.getArgument(0)
                + Arrays.toString(Arrays.copyOfRange(i.getArguments(), 1, i.getArguments().length)));
    }

    private static AudioTrack track(String title) {
        AudioTrack track = mock(AudioTrack.class);
        when(track.getInfo()).thenReturn(new AudioTrackInfo(title, "author", 1000, "id", false, "uri"));
        return track;
    }

    @Test
    void itSaysWhatPlaysWhatComesNextAndTheModes() {
        AudioTrack current = track("Current");
        List<AudioTrack> queue = List.of(track("Next"));
        when(player.getPlayingTrack()).thenReturn(current);
        when(scheduler.getQueue()).thenReturn(queue);
        when(scheduler.isLoopQueueMode()).thenReturn(true);

        assertEquals("music.state.playing[Current] ; music.state.next[1, Next] ; music.state.volume[10]"
                + " ; music.state.loop_queue", PlayerSummary.describe(player, lang));
    }

    @Test
    void aLongQueueIsCountedAndNotRecited() {
        AudioTrack current = track("x".repeat(200));
        List<AudioTrack> queue = IntStream.range(0, 40).mapToObj(i -> track("Track " + i)).toList();
        when(player.getPlayingTrack()).thenReturn(current);
        when(scheduler.getQueue()).thenReturn(queue);

        String state = PlayerSummary.describe(player, lang);

        assertTrue(state.contains("[40, Track 0, Track 1, Track 2...]"), state);
        assertTrue(state.length() < 300, "it is sent with every request: " + state.length());
    }

    @Test
    void nothingPlayingIsSaid() {
        assertTrue(PlayerSummary.describe(player, lang).startsWith("music.state.nothing"));
    }
}
