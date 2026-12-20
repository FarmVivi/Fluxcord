package fr.farmvivi.fluxcord.plugins.aiaudio;

import fr.farmvivi.fluxcord.api.metrics.MetricCounter;
import fr.farmvivi.fluxcord.api.metrics.MetricGauge;
import fr.farmvivi.fluxcord.api.metrics.MetricHistogram;
import fr.farmvivi.fluxcord.api.metrics.MetricReading;
import fr.farmvivi.fluxcord.api.metrics.Metrics;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn;
import fr.farmvivi.fluxcord.plugins.aiaudio.realtime.RealtimeProtocol;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

class VoiceMetricsTest {

    /** Adds up what is counted, by name and labels. */
    private static final class Counted implements Metrics {
        private final Map<String, Double> values = new HashMap<>();

        @Override
        public MetricCounter counter(String name, String help, String... labels) {
            return (amount, given) -> {
                assertEquals(labels.length, given.length, name);
                values.merge(name + List.of(given), amount, Double::sum);
            };
        }

        @Override
        public MetricGauge gauge(String name, String help, String... labels) {
            return (value, given) -> { };
        }

        @Override
        public void gauge(String name, String help, Consumer<MetricReading> reader, String... labels) {
        }

        @Override
        public MetricHistogram histogram(String name, String help, double[] buckets, String... labels) {
            return (value, given) -> assertEquals(labels.length, given.length, name);
        }
    }

    private final Counted counted = new Counted();
    private final VoiceMetrics metrics = new VoiceMetrics(counted, LoggerFactory.getLogger("test"),
            AiSettings.Prices.DEFAULTS, "m");

    @Test
    void anAnswerIsCountedByServerAndChannelAndNeverByPerson() {
        metrics.billed(new RealtimeProtocol.Event.Usage(2_000, 1_000, 0, 100, 100),
                new Turn(1, "user-1", "Victor", "g1", "Server", "c1", "Channel", ""));

        // 2000 x 0.75 + 1000 x 3 + 100 x 4.5 + 100 x 12, per million
        assertEquals(0.00615, counted.values.get("cost_dollars_total[g1, c1, m]"), 1e-9);
        assertEquals(1_000, counted.values.get("tokens_total[g1, c1, m, audio_in]"));
        assertTrue(counted.values.keySet().stream().noneMatch(key -> key.contains("user-1") || key.contains("Victor")));
    }

    @Test
    void cachedTokensAreNotCountedTwice() {
        metrics.billed(new RealtimeProtocol.Event.Usage(2_000, 1_000, 2_500, 0, 0), null);

        assertEquals((500 * 3.0 + 2_500 * 0.15) / 1e6, counted.values.get("cost_dollars_total[, , m]"), 1e-12);
        assertEquals(0, counted.values.get("tokens_total[, , m, text_in]"));
        assertEquals(500, counted.values.get("tokens_total[, , m, audio_in]"));
        assertEquals(2_500, counted.values.get("tokens_total[, , m, cached_in]"));
    }

    @Test
    void runningOutOfCreditIsToldApartFromTheRest() {
        assertEquals("no_credit", VoiceMetrics.reason(
                "the realtime connection closed: 1011 Your prepayment credits are depleted."));
        assertEquals("rate_limit", VoiceMetrics.reason("closed: 1011 RESOURCE_EXHAUSTED"));
        assertEquals("connection", VoiceMetrics.reason("the realtime connection closed: 1006"));
        assertEquals("other", VoiceMetrics.reason(null));
    }
}
