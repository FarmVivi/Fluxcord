package fr.farmvivi.fluxcord.api.metrics;

/** Something that only goes up. */
@FunctionalInterface
public interface MetricCounter {

    /**
     * @param amount how much to add, zero or more
     * @param labels the label values, in the order the names were declared
     */
    void add(double amount, String... labels);

    /** Adds one. */
    default void increment(String... labels) {
        add(1, labels);
    }
}
