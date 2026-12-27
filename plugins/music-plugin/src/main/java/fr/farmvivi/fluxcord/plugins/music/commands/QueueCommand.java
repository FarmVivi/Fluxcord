package fr.farmvivi.fluxcord.plugins.music.commands;

import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import fr.farmvivi.fluxcord.api.command.CommandContext;
import fr.farmvivi.fluxcord.plugins.music.MusicPlugin;
import fr.farmvivi.fluxcord.plugins.music.player.MusicPlayer;
import fr.farmvivi.fluxcord.plugins.music.util.TrackText;
import fr.farmvivi.fluxcord.plugins.music.utils.TimeParser;
import net.dv8tion.jda.api.EmbedBuilder;

import java.awt.*;
import java.util.ArrayList;
import java.util.List;

/**
 * Command to display the music queue.
 */
public class QueueCommand extends MusicCommand {
    private static final int TRACKS_PER_PAGE = 10;
    public QueueCommand(MusicPlugin plugin) {
        super(plugin);
    }

    public void execute(CommandContext ctx, int page) {
        MusicPlayer player = player(ctx).orElse(null);
        if (player == null) {
            return;
        }
        List<AudioTrack> queue = player.getTrackScheduler().getQueue();

        if (queue.isEmpty() && player.getPlayingTrack() == null) {
            ctx.replyError(text(ctx, "music.queue.empty"));
            return;
        }


        EmbedBuilder embed = new EmbedBuilder()
                .setColor(Color.BLUE)
                .setTitle(text(ctx, "music.queue.title"));

        // Add current track
        AudioTrack current = player.getPlayingTrack();
        if (current != null) {
            String status = player.isPaused() ? "⏸️" : "▶️";
            embed.addField(
                    text(ctx, "music.queue.now_playing"),
                    String.format("%s %s - %s",
                            status,
                            TrackText.link(current.getInfo().title, current.getInfo().uri),
                            TimeParser.formatTime(current.getDuration())
                    ),
                    false
            );
        }

        if (!queue.isEmpty()) {
            int totalPages = (queue.size() + TRACKS_PER_PAGE - 1) / TRACKS_PER_PAGE;
            page = Math.max(1, Math.min(page, totalPages));

            int start = (page - 1) * TRACKS_PER_PAGE;
            int end = Math.min(start + TRACKS_PER_PAGE, queue.size());

            List<String> lines = new ArrayList<>();
            for (int i = start; i < end; i++) {
                AudioTrack track = queue.get(i);
                lines.add(String.format("%d. %s - %s",
                        i + 1,
                        TrackText.link(track.getInfo().title, track.getInfo().uri),
                        TimeParser.formatTime(track.getDuration())
                ));
            }

            String name = text(ctx, "music.queue.upcoming", queue.size());
            for (String field : TrackText.fields(lines)) {
                embed.addField(name, field, false);
                name = EmbedBuilder.ZERO_WIDTH_SPACE;
            }

            // Add page info
            if (totalPages > 1) {
                embed.setFooter(text(ctx, "music.queue.page", page, totalPages));
            }

            // Add total duration
            long totalDuration = queue.stream()
                    .mapToLong(t -> t.getDuration())
                    .filter(d -> d != Long.MAX_VALUE)
                    .sum();

            if (totalDuration > 0) {
                embed.addField(
                        text(ctx, "music.queue.duration"),
                        TimeParser.formatTime(totalDuration),
                        true
                );
            }
        }

        // Add playback modes
        if (player.getTrackScheduler().isLoopMode() ||
                player.getTrackScheduler().isLoopQueueMode() ||
                player.getTrackScheduler().isShuffleMode()) {

            StringBuilder modes = new StringBuilder();
            if (player.getTrackScheduler().isLoopMode()) {
                modes.append("🔂 ");
            }
            if (player.getTrackScheduler().isLoopQueueMode()) {
                modes.append("🔁 ");
            }
            if (player.getTrackScheduler().isShuffleMode()) {
                modes.append("🔀 ");
            }

            embed.addField(
                    text(ctx, "music.queue.modes"),
                    modes.toString(),
                    true
            );
        }

        ctx.replyEmbed(embed);
    }
}