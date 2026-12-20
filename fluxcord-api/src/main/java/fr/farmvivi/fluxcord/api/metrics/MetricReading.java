package fr.farmvivi.fluxcord.api.metrics;

/** Where a gauge read on demand puts its values, one call per combination of labels. */
@FunctionalInterface
public interface MetricReading {

    /**
     * @param value  what it is now
     * @param labels the label values, in the order the names were declared
     */
    void set(double value, String... labels);
}
