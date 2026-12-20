package fr.farmvivi.fluxcord.plugins.aiaudio;

import fr.farmvivi.fluxcord.api.audio.events.AudioConnectionClosingEvent;
import fr.farmvivi.fluxcord.api.event.EventHandler;

/**
 * Stops talking and listening when the bot is asked to leave the voice channel.
 *
 * <p>Asked by voice, this runs while the model is still in the call that made it leave: the session closes with
 * it, and nothing is said into a channel the bot is no longer in.
 */
public class VoiceLeaveListener {

    private final AIAudioPlugin plugin;

    public VoiceLeaveListener(AIAudioPlugin plugin) {
        this.plugin = plugin;
    }

    @EventHandler
    public void onConnectionClosing(AudioConnectionClosingEvent event) {
        var guild = event.getGuild();
        // The gate first: it would otherwise hand the audio back to a transcriber that is being stopped.
        if (plugin.getWakeGate() != null) {
            plugin.getWakeGate().disengage(guild, "the bot was asked to leave the voice channel");
        }
        if (plugin.getRealtime() != null) {
            plugin.getRealtime().stop(guild);
        }
        if (plugin.getConversation() != null) {
            plugin.getConversation().stop(guild);
        }
        if (plugin.getSpeechRecognition() != null) {
            plugin.getSpeechRecognition().stop(guild);
        }
        if (plugin.getTextToSpeech() != null) {
            plugin.getTextToSpeech().stop(guild);
        }
    }
}
