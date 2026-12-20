package fr.farmvivi.fluxcord.api.metrics;

import java.util.function.Consumer;

/**
 * Numbers a plugin wants to be seen on a dashboard, served by the core on {@code /metrics} in the Prometheus format.
 *
 * <p>Get yours from {@code PluginContext.getMetrics()}. Names are given their prefix by the core
 * ({@code fluxcord_<plugin>_}) and everything is removed with the plugin, so there is nothing to clean up. When an
 * operator has switched metrics off, the same calls simply do nothing: a plugin never has to check.
 *
 * <pre>{@code
 * MetricCounter sold = getMetrics().counter("tickets_total", "Tickets sold", "guild");
 * sold.increment(guild.getId());
 *
 * getMetrics().gauge("queue_size", "Tracks waiting", reading ->
 *         players.forEach(player -> reading.set(player.queueSize(), player.guildId())), "guild");
 * }</pre>
 *
 * <p>Follow the Prometheus naming rules: lower case, the unit at the end ({@code _seconds}, {@code _bytes}), and
 * {@code _total} for a counter.
 *
 * <p><strong>A label value must come from a short list</strong>: a server, a command, a result. Every new value is one
 * more series kept for months, so never a user, a message or a title. That kind of detail belongs in a log line:
 *
 * <pre>{@code
 * logger.atInfo().addKeyValue("guild", guildId).addKeyValue("user", userId).log("Ticket sold");
 * }</pre>
 *
 * <p>Nothing here throws. A wrong name or a wrong number of labels is logged once, and what it measured is lost.
 */
public interface Metrics {

    /**
     * Something that only goes up, such as a number of requests.
     *
     * @param name   the name, ending in {@code _total}
     * @param help   one sentence for whoever reads the dashboard
     * @param labels the label names, in the order their values will be given
     * @return the counter; asking twice for the same name gives the same one
     */
    MetricCounter counter(String name, String help, String... labels);

    /**
     * Something that goes up and down, set by the plugin when it changes.
     *
     * @param name   the name
     * @param help   one sentence for whoever reads the dashboard
     * @param labels the label names, in the order their values will be given
     * @return the gauge; asking twice for the same name gives the same one
     */
    MetricGauge gauge(String name, String help, String... labels);

    /**
     * Something read when somebody looks, which is best for what the plugin already knows: a value that no longer
     * exists disappears by itself.
     *
     * @param name   the name
     * @param help   one sentence for whoever reads the dashboard
     * @param reader called at each reading, from another thread; it must be quick and must not block
     * @param labels the label names, in the order their values will be given
     */
    void gauge(String name, String help, Consumer<MetricReading> reader, String... labels);

    /**
     * How long things take, or how big they are, spread over buckets.
     *
     * @param name    the name, ending in its unit, {@code _seconds} for a duration
     * @param help    one sentence for whoever reads the dashboard
     * @param buckets the upper bounds, in increasing order, or null for the usual ones from 5 ms to 10 s
     * @param labels  the label names, in the order their values will be given
     * @return the histogram; asking twice for the same name gives the same one
     */
    MetricHistogram histogram(String name, String help, double[] buckets, String... labels);

    /** @return metrics that are measured by nobody */
    static Metrics none() {
        return NoMetrics.INSTANCE;
    }
}
