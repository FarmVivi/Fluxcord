package fr.farmvivi.fluxcord.api.audio.events;

import net.dv8tion.jda.api.entities.Guild;

/**
 * Fired just before the bot leaves a voice channel because somebody asked it to.
 *
 * <p>The moment for each plugin to put its things away: stop what it plays, stop listening, forget what it would
 * resume after a restart. The connection is still open while this is handled. A connection lost for any other
 * reason does not fire it.
 */
public class AudioConnectionClosingEvent extends AudioEvent {

    /** @param guild the guild whose voice channel is about to be left */
    public AudioConnectionClosingEvent(Guild guild) {
        super(guild);
    }
}
