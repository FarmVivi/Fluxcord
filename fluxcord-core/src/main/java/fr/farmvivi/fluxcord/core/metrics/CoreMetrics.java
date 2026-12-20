package fr.farmvivi.fluxcord.core.metrics;

import fr.farmvivi.fluxcord.api.discord.DiscordAPI;
import fr.farmvivi.fluxcord.api.metrics.Metrics;
import fr.farmvivi.fluxcord.api.plugin.Plugin;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.entities.Guild;

import java.util.Collection;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * What the engine says about itself: the build, Discord, the servers, the plugins.
 *
 * <p>Everything else carries the id of a server or of a channel, because names change and each name would be a new
 * series. {@code fluxcord_guild_info} and {@code fluxcord_voice_channel_info} give the names, to be joined in a
 * dashboard: {@code ... * on(guild) group_left(name) fluxcord_guild_info}.
 */
public final class CoreMetrics {

    private CoreMetrics() {
    }

    /**
     * @param metrics the core's own metrics
     * @param version the running version
     * @param discord the connection, which may not be up yet when somebody reads
     * @param plugins the loaded plugins
     */
    public static void register(Metrics metrics, String version, DiscordAPI discord,
                                Supplier<Collection<Plugin>> plugins) {
        metrics.gauge("build_info", "The running version", reading -> reading.set(1, version), "version");
        metrics.gauge("plugin_info", "The loaded plugins and their state", reading -> plugins.get().forEach(plugin ->
                        reading.set(1, plugin.getId(), plugin.getVersion(), plugin.getLifecycle().name().toLowerCase())),
                "plugin", "version", "state");
        metrics.gauge("discord_connected", "1 while connected to Discord", reading -> {
            JDA jda = discord.getJDA();
            reading.set(jda != null && jda.getStatus() == JDA.Status.CONNECTED ? 1 : 0);
        });
        metrics.gauge("discord_gateway_ping_seconds", "Last heartbeat round trip with Discord",
                connected(discord, (jda, reading) -> {
                    if (jda.getGatewayPing() >= 0) {
                        reading.set(jda.getGatewayPing() / 1000.0);
                    }
                }));
        metrics.gauge("guild_info", "The name of each server", connected(discord, (jda, reading) ->
                jda.getGuilds().forEach(guild -> reading.set(1, guild.getId(), guild.getName()))), "guild", "name");
        metrics.gauge("guild_members", "Members of each server", connected(discord, (jda, reading) ->
                jda.getGuilds().forEach(guild -> reading.set(guild.getMemberCount(), guild.getId()))), "guild");
        metrics.gauge("voice_channel_info", "The name of each voice channel", connected(discord, (jda, reading) ->
                jda.getGuilds().forEach(guild -> guild.getVoiceChannels().forEach(channel ->
                        reading.set(1, guild.getId(), channel.getId(), channel.getName())))), "guild", "channel", "name");
        metrics.gauge("voice_connected", "1 while the bot is in a voice channel of the server",
                connected(discord, (jda, reading) -> jda.getGuilds().forEach(guild ->
                        reading.set(inVoice(guild) ? 1 : 0, guild.getId()))), "guild");
    }

    private static boolean inVoice(Guild guild) {
        return guild.getAudioManager().isConnected();
    }

    private interface Read {
        void from(JDA jda, fr.farmvivi.fluxcord.api.metrics.MetricReading reading);
    }

    /** Says nothing at all while there is no connection, rather than zero, which would be a lie. */
    private static Consumer<fr.farmvivi.fluxcord.api.metrics.MetricReading> connected(DiscordAPI discord, Read read) {
        return reading -> {
            JDA jda = discord.getJDA();
            if (jda != null && jda.getStatus() == JDA.Status.CONNECTED) {
                read.from(jda, reading);
            }
        };
    }
}
