package fr.farmvivi.fluxcord.plugins.music;

import fr.farmvivi.fluxcord.api.audio.events.AudioConnectionClosingEvent;
import fr.farmvivi.fluxcord.api.event.EventHandler;
import fr.farmvivi.fluxcord.plugins.music.player.MusicPlayer;

/**
 * Puts the music away when the bot is asked to leave the voice channel.
 *
 * <p>At once, unlike a connection that drops: nobody is coming back, so the queue, the player message and the
 * playback that would be resumed after a restart all go.
 */
public class VoiceLeaveListener {

    private final MusicManager musicManager;

    public VoiceLeaveListener(MusicManager musicManager) {
        this.musicManager = musicManager;
    }

    @EventHandler
    public void onConnectionClosing(AudioConnectionClosingEvent event) {
        musicManager.findPlayer(event.getGuild().getId()).ifPresent(MusicPlayer::handleDisconnect);
    }
}
