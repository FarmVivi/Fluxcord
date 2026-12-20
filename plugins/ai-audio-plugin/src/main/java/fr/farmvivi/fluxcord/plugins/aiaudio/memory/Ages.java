package fr.farmvivi.fluxcord.plugins.aiaudio.memory;

import java.time.Duration;

/** Ages in words: a model reasons about "20 minutes ago" and not about an epoch. */
public final class Ages {

    private Ages() {
    }

    /**
     * @param elapsedMs how long ago, in milliseconds; a negative one, from two clocks that disagree, is now
     * @return the age, rounded down
     */
    public static String ago(long elapsedMs) {
        Duration elapsed = Duration.ofMillis(Math.max(0, elapsedMs));
        if (elapsed.toMinutes() < 1) {
            return "just now";
        }
        if (elapsed.toHours() < 1) {
            return elapsed.toMinutes() + " minute(s) ago";
        }
        if (elapsed.toDays() < 1) {
            return elapsed.toHours() + " hour(s) ago";
        }
        return elapsed.toDays() + " day(s) ago";
    }
}
