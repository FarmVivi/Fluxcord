package fr.farmvivi.fluxcord.plugins.music.player;

import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import fr.farmvivi.fluxcord.api.language.PluginLanguageAdapter;

import java.util.ArrayList;
import java.util.List;

/**
 * What a player is doing, in one short line.
 *
 * <p>For whoever runs commands without seeing the player message. Kept short on purpose: it is read again with
 * every request, so it names the next few tracks and only counts the others.
 */
public final class PlayerSummary {

    private static final int NAMED_TRACKS = 3;
    private static final int MAX_TITLE = 60;

    private PlayerSummary() {
    }

    /**
     * @param player the player
     * @param lang   the plugin's translations
     * @return the line
     */
    public static String describe(MusicPlayer player, PluginLanguageAdapter lang) {
        AudioTrack track = player.getPlayingTrack();
        List<AudioTrack> queue = player.getTrackScheduler().getQueue();
        List<String> parts = new ArrayList<>();
        if (track == null) {
            parts.add(lang.getString("music.state.nothing"));
        } else {
            parts.add(lang.getString(player.isPaused() ? "music.state.paused" : "music.state.playing", title(track)));
        }
        if (!queue.isEmpty()) {
            String next = String.join(", ", queue.stream().limit(NAMED_TRACKS).map(PlayerSummary::title).toList());
            parts.add(lang.getString("music.state.next", String.valueOf(queue.size()),
                    queue.size() > NAMED_TRACKS ? next + "..." : next));
        }
        parts.add(lang.getString("music.state.volume", String.valueOf(player.getVolume())));
        if (player.getTrackScheduler().isLoopMode()) {
            parts.add(lang.getString("music.state.loop_track"));
        }
        if (player.getTrackScheduler().isLoopQueueMode()) {
            parts.add(lang.getString("music.state.loop_queue"));
        }
        if (player.getTrackScheduler().isShuffleMode()) {
            parts.add(lang.getString("music.state.shuffle"));
        }
        return String.join(" ; ", parts);
    }

    private static String title(AudioTrack track) {
        String title = track.getInfo().title == null ? "?" : track.getInfo().title;
        return title.length() > MAX_TITLE ? title.substring(0, MAX_TITLE) + "..." : title;
    }
}
