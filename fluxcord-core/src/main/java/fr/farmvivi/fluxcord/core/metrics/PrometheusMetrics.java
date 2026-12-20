package fr.farmvivi.fluxcord.core.metrics;

import fr.farmvivi.fluxcord.api.metrics.MetricCounter;
import fr.farmvivi.fluxcord.api.metrics.MetricGauge;
import fr.farmvivi.fluxcord.api.metrics.MetricHistogram;
import fr.farmvivi.fluxcord.api.metrics.MetricReading;
import fr.farmvivi.fluxcord.api.metrics.Metrics;
import io.prometheus.metrics.core.metrics.Counter;
import io.prometheus.metrics.core.metrics.Gauge;
import io.prometheus.metrics.core.metrics.GaugeWithCallback;
import io.prometheus.metrics.core.metrics.Histogram;
import io.prometheus.metrics.expositionformats.ExpositionFormatWriter;
import io.prometheus.metrics.expositionformats.ExpositionFormats;
import io.prometheus.metrics.instrumentation.jvm.JvmMetrics;
import io.prometheus.metrics.model.registry.Collector;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Every number the bot exposes, the core's and the plugins', behind the {@link Metrics} contract.
 *
 * <p>The official Prometheus library does the counting and the writing. It stays in the core: a plugin compiled
 * against it would break at its first major version, and one more library would have to be shared between classloaders.
 */
public final class PrometheusMetrics {

    /**
     * How many combinations of labels one metric may have. Each is kept in memory here and for months in Prometheus,
     * so a plugin that labels by user or by title must not be able to fill either.
     */
    static final int MAX_SERIES = 5_000;

    private static final Logger logger = LoggerFactory.getLogger(PrometheusMetrics.class);

    private final PrometheusRegistry registry = new PrometheusRegistry();
    private final ExpositionFormats formats = ExpositionFormats.init();
    private final Map<String, Scope> scopes = new ConcurrentHashMap<>();

    /** @param jvm whether to expose memory, garbage collection and threads as well */
    public PrometheusMetrics(boolean jvm) {
        if (jvm) {
            JvmMetrics.builder().register(registry);
        }
    }

    /** What {@code /metrics} answers. */
    public record Page(String contentType, byte[] body) {
    }

    /**
     * Reads everything.
     *
     * @param accept the {@code Accept} header of whoever is asking, or null
     * @return the page, in the format they prefer
     */
    public Page scrape(String accept) throws IOException {
        ExpositionFormatWriter writer = formats.findWriter(accept);
        ByteArrayOutputStream out = new ByteArrayOutputStream(16_384);
        writer.write(out, registry.scrape());
        return new Page(writer.getContentType(), out.toByteArray());
    }

    /** @return where the core puts its own, named {@code fluxcord_...} */
    public Metrics core() {
        return scopes.computeIfAbsent("", id -> new Scope("fluxcord_"));
    }

    /**
     * @param pluginId the plugin
     * @return where that plugin puts its own, named {@code fluxcord_<plugin>_...}
     */
    public Metrics plugin(String pluginId) {
        return scopes.computeIfAbsent(pluginId, id -> new Scope(prefix(id)));
    }

    /** Removes everything a plugin exposed. The plugin may declare it again, when it is enabled again. */
    public void release(String pluginId) {
        Scope scope = scopes.get(pluginId);
        if (scope != null) {
            scope.clear();
        }
    }

    /** {@code music-plugin} is {@code fluxcord_music_}: the word "plugin" tells nobody anything in a dashboard. */
    static String prefix(String pluginId) {
        String name = pluginId.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "_").replaceAll("^_|_$", "");
        return "fluxcord_" + name.replaceAll("_plugin$", "") + "_";
    }

    /** The metrics of one owner. */
    private final class Scope implements Metrics {

        private final String prefix;
        private final Map<String, Registered> registered = new ConcurrentHashMap<>();

        private Scope(String prefix) {
            this.prefix = prefix;
        }

        /** @param type what was asked for, labels included, so that a second request can be compared with it */
        private record Registered(String type, Collector collector, Object handle) {
        }

        @Override
        public MetricCounter counter(String name, String help, String... labels) {
            return register(MetricCounter.class, name, labels, () -> {
                Counter counter = Counter.builder().name(prefix + name).help(help).labelNames(labels).build();
                Guard guard = new Guard(prefix + name, labels.length);
                return new Registered("", counter, (MetricCounter) (amount, values) -> guard.run(values, () ->
                        counter.labelValues(values).inc(amount)));
            }, Metrics.none().counter(name, help, labels));
        }

        @Override
        public MetricGauge gauge(String name, String help, String... labels) {
            return register(MetricGauge.class, name, labels, () -> {
                Gauge gauge = Gauge.builder().name(prefix + name).help(help).labelNames(labels).build();
                Guard guard = new Guard(prefix + name, labels.length);
                return new Registered("", gauge, (MetricGauge) (value, values) -> guard.run(values, () ->
                        gauge.labelValues(values).set(value)));
            }, Metrics.none().gauge(name, help, labels));
        }

        @Override
        public void gauge(String name, String help, Consumer<MetricReading> reader, String... labels) {
            register(MetricReading.class, name, labels, () -> {
                Guard guard = new Guard(prefix + name, labels.length);
                GaugeWithCallback gauge = GaugeWithCallback.builder().name(prefix + name).help(help).labelNames(labels)
                        .callback(callback -> {
                            guard.reset();
                            try {
                                reader.accept((value, values) -> guard.runOnce(values, () ->
                                        callback.call(value, values)));
                            } catch (RuntimeException e) {
                                // One plugin that cannot count must not hide what all the others say.
                                guard.complain(e.toString());
                            }
                        }).build();
                return new Registered("", gauge, (MetricReading) (value, values) -> { });
            }, (value, values) -> { });
        }

        @Override
        public MetricHistogram histogram(String name, String help, double[] buckets, String... labels) {
            return register(MetricHistogram.class, name, labels, () -> {
                Histogram.Builder builder = Histogram.builder().name(prefix + name).help(help).labelNames(labels)
                        .classicOnly();
                if (buckets != null && buckets.length > 0) {
                    builder.classicUpperBounds(buckets);
                }
                Histogram histogram = builder.build();
                Guard guard = new Guard(prefix + name, labels.length);
                return new Registered("", histogram, (MetricHistogram) (value, values) -> guard.run(values, () ->
                        histogram.labelValues(values).observe(value)));
            }, Metrics.none().histogram(name, help, buckets, labels));
        }

        private synchronized <T> T register(Class<T> kind, String name, String[] labels, Supplier<Registered> create,
                                            T otherwise) {
            String type = kind.getSimpleName() + Arrays.toString(labels);
            Registered existing = registered.get(name);
            if (existing != null) {
                if (existing.type().equals(type)) {
                    return kind.cast(existing.handle());
                }
                logger.warn("Metric {}{} is already declared as {}, so {} is not measured", prefix, name,
                        existing.type(), type);
                return otherwise;
            }
            try {
                Registered created = create.get();
                registry.register(created.collector());
                registered.put(name, new Registered(type, created.collector(), created.handle()));
                return kind.cast(created.handle());
            } catch (RuntimeException e) {
                logger.warn("Metric {}{} is not valid, so it is not measured: {}", prefix, name, e.getMessage());
                return otherwise;
            }
        }

        private synchronized void clear() {
            registered.values().forEach(metric -> registry.unregister(metric.collector()));
            registered.clear();
        }
    }

    /** Keeps one metric from throwing at whoever measures, and from growing without end. Complains once. */
    private static final class Guard {

        private final String name;
        private final int labels;
        private final Set<List<String>> series = ConcurrentHashMap.newKeySet();
        private volatile boolean complained;

        private Guard(String name, int labels) {
            this.name = name;
            this.labels = labels;
        }

        private void run(String[] values, Runnable measure) {
            if (values.length != labels || Arrays.asList(values).contains(null)) {
                complain("it takes " + labels + " label value(s), none of them null, and was given "
                        + Arrays.toString(values));
                return;
            }
            List<String> key = List.of(values);
            if (!series.contains(key)) {
                if (series.size() >= MAX_SERIES) {
                    complain("more than " + MAX_SERIES + " combinations of labels; the new ones are dropped");
                    return;
                }
                series.add(key);
            }
            try {
                measure.run();
            } catch (RuntimeException e) {
                complain(e.getMessage());
            }
        }

        /** For a reading, where the same labels twice would make the whole page unreadable. */
        private void runOnce(String[] values, Runnable measure) {
            if (values.length == labels && !Arrays.asList(values).contains(null)
                    && series.contains(List.of(values))) {
                complain("given twice in one reading: " + Arrays.toString(values));
                return;
            }
            run(values, measure);
        }

        private void reset() {
            series.clear();
        }

        private void complain(String why) {
            if (!complained) {
                complained = true;
                logger.warn("Metric {} is not measured correctly: {}", name, why);
            }
        }
    }
}
