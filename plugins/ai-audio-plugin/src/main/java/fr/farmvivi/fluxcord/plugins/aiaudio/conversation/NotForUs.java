package fr.farmvivi.fluxcord.plugins.aiaudio.conversation;

import fr.farmvivi.fluxcord.api.audio.PcmAudio;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn;
import org.slf4j.Logger;

import java.util.Collection;

/**
 * The trace of a sentence the bot heard and left alone.
 *
 * <p>Seen in production, 2026-12-20: fifteen sentences in a row got no answer, and nothing at {@code INFO} said
 * whether the name had not been said, had been misspelt, or was not the one the bot answers to. What was said is
 * never part of it: that level is kept in production.
 */
public final class NotForUs {

    private NotForUs() {
    }

    /**
     * @param text    what was said
     * @param wakes   the names that wake the bot
     * @param persona its name in the configuration, which may not be one of them
     * @return why the sentence did not wake it, as a short code
     */
    static String reason(String text, Collection<String> wakes, String persona) {
        if (persona != null && Address.usable(java.util.List.of(persona)).size() == 1
                && Address.addressed(text, java.util.List.of(persona))) {
            return "persona_name_does_not_wake";
        }
        return Address.almostSaid(text, wakes) ? "name_almost_heard" : "name_not_heard";
    }

    /**
     * @param reason a short code
     * @param turn   the sentence, of which only the place and the speaker's id are written
     * @param audio  its recording, for its length; may be null
     */
    public static void log(Logger logger, String reason, Turn turn, PcmAudio audio) {
        logger.atInfo()
                .addKeyValue("event", "sentence_not_for_the_bot")
                .addKeyValue("reason", reason)
                .addKeyValue("guild", turn.guildId())
                .addKeyValue("channel", turn.channelId())
                .addKeyValue("user", turn.userId())
                .addKeyValue("duration_ms", audio == null ? 0 : audio.duration().toMillis())
                .log("Sentence not for the bot");
    }
}
