package fr.farmvivi.fluxcord.api.metrics;

import java.util.function.Consumer;

/** What a plugin is given when metrics are switched off. */
final class NoMetrics implements Metrics {

    static final NoMetrics INSTANCE = new NoMetrics();

    private static final MetricCounter COUNTER = (amount, labels) -> { };
    private static final MetricGauge GAUGE = (value, labels) -> { };
    private static final MetricHistogram HISTOGRAM = (value, labels) -> { };

    private NoMetrics() {
    }

    @Override
    public MetricCounter counter(String name, String help, String... labels) {
        return COUNTER;
    }

    @Override
    public MetricGauge gauge(String name, String help, String... labels) {
        return GAUGE;
    }

    @Override
    public void gauge(String name, String help, Consumer<MetricReading> reader, String... labels) {
        // nobody will read it
    }

    @Override
    public MetricHistogram histogram(String name, String help, double[] buckets, String... labels) {
        return HISTOGRAM;
    }
}
