package fr.farmvivi.fluxcord.plugins.aiaudio.persona;

import fr.farmvivi.fluxcord.plugins.aiaudio.AIAudioPlugin;
import fr.farmvivi.fluxcord.plugins.aiaudio.AiSettings;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.ConversationMemory;

import java.util.function.LongSupplier;

/**
 * Asks the model how a channel actually feels, and moves the bot's mood there towards what it says.
 *
 * <p>This replaces adding a little energy per sentence, which measured activity rather than mood: the bot grew
 * livelier while being told bad news.
 */
public class RoomReader {

    private final AIAudioPlugin plugin;
    private final ConversationMemory memory;
    private final MoodReader reader;
    private final LongSupplier clock;

    public RoomReader(AIAudioPlugin plugin, ConversationMemory memory, MoodReader reader, LongSupplier clock) {
        this.plugin = plugin;
        this.memory = memory;
        this.reader = reader;
        this.clock = clock;
    }

    /** Reads what was last said in one channel. Waits for the model, so never call it before an answer. */
    public void read(String guildId, String channelId) {
        AiSettings.PersonaSettings persona = plugin.getSettings().persona();
        PersonaStore store = plugin.getPersonaStore();
        if (!persona.moodEnabled() || !persona.moodFromModel() || store == null) {
            return;
        }
        reader.read(memory.channelHistory(guildId, channelId, Math.max(MoodReader.MAX_TURNS,
                plugin.getSettings().chat().historyTurns()))).ifPresent(reading -> {
            long now = clock.getAsLong();
            double[] deltas = reading.deltasFrom(store.mood(guildId, channelId, now), persona.moodWeight());
            store.nudgeMood(guildId, channelId, deltas[0], deltas[1], now);
            plugin.getLogger().debug("The room reads energy {} warmth {}; moving the mood by {} and {}",
                    reading.energy(), reading.warmth(), deltas[0], deltas[1]);
        });
    }
}
