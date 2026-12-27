package fr.farmvivi.fluxcord.plugins.music.commands;

import com.sedmelluq.discord.lavaplayer.track.AudioTrack;
import fr.farmvivi.fluxcord.api.command.CommandContext;
import fr.farmvivi.fluxcord.plugins.music.MusicPlugin;
import fr.farmvivi.fluxcord.plugins.music.util.ProgressBar;
import fr.farmvivi.fluxcord.plugins.music.player.MusicPlayer;
import fr.farmvivi.fluxcord.plugins.music.util.TrackText;
import fr.farmvivi.fluxcord.plugins.music.utils.TimeParser;
import net.dv8tion.jda.api.EmbedBuilder;
import net.dv8tion.jda.api.entities.MessageEmbed;

import java.awt.*;

/**
 * Command to display the currently playing track.
 */
public class NowPlayingCommand extends MusicCommand {

    public NowPlayingCommand(MusicPlugin plugin) {
        super(plugin);
    }

    public void execute(CommandContext ctx) {
        MusicPlayer player = player(ctx).orElse(null);
        if (player == null) {
            return;
        }
        AudioTrack track = player.getPlayingTrack();

        if (track == null) {
            ctx.replyError(text(ctx, "music.error.nothing_playing"));
            return;
        }

        EmbedBuilder embed = new EmbedBuilder()
                .setColor(player.isPaused() ? Color.ORANGE : Color.GREEN)
                .setTitle(text(ctx, "music.nowplaying.title"));

        // Thumbnail
        if (track.getInfo().artworkUrl != null) {
            embed.setThumbnail(track.getInfo().artworkUrl);
        }

        // Track info
        embed.addField(
                text(ctx, "music.nowplaying.track"),
                TrackText.link(track.getInfo().title, track.getInfo().uri),
                false
        );

        // Author/Artist
        if (track.getInfo().author != null && !track.getInfo().author.isEmpty()) {
            embed.addField(
                    text(ctx, "music.nowplaying.author"),
                    TrackText.cut(track.getInfo().author, MessageEmbed.VALUE_MAX_LENGTH),
                    true
            );
        }

        // Duration and progress
        if (track.getDuration() != Long.MAX_VALUE) {
            String progressBar = createProgressBar(track);
            String timeInfo = String.format("%s / %s",
                    TimeParser.formatTime(track.getPosition()),
                    TimeParser.formatTime(track.getDuration())
            );

            embed.addField(
                    text(ctx, "music.nowplaying.progress"),
                    progressBar + "\n" + timeInfo,
                    false
            );
        } else {
            embed.addField(
                    text(ctx, "music.nowplaying.duration"),
                    text(ctx, "music.nowplaying.live"),
                    true
            );
        }

        // Volume
        embed.addField(
                text(ctx, "music.nowplaying.volume"),
                player.getVolume() + "%",
                true
        );

        // Status
        if (player.isPaused()) {
            embed.addField(
                    text(ctx, "music.nowplaying.status"),
                    text(ctx, "music.nowplaying.paused"),
                    true
            );
        }

        ctx.replyEmbed(embed);
    }

    private String createProgressBar(AudioTrack track) {
        return ProgressBar.of(track.getPosition(), track.getDuration());
    }
}