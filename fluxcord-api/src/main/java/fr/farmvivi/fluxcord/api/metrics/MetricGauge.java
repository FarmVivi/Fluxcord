package fr.farmvivi.fluxcord.api.metrics;

/** Something that goes up and down. */
@FunctionalInterface
public interface MetricGauge {

    /**
     * @param value  what it is now
     * @param labels the label values, in the order the names were declared
     */
    void set(double value, String... labels);
}
