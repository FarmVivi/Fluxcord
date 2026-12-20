package fr.farmvivi.fluxcord.api.metrics;

import java.time.Duration;

/** How long things take, or how big they are. */
@FunctionalInterface
public interface MetricHistogram {

    /**
     * @param value  one measure, in the unit the name ends with
     * @param labels the label values, in the order the names were declared
     */
    void observe(double value, String... labels);

    /** One duration, for a histogram in seconds. */
    default void observe(Duration duration, String... labels) {
        observe(duration.toNanos() / 1e9, labels);
    }
}
