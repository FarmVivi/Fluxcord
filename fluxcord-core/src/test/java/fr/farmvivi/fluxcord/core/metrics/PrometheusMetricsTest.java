package fr.farmvivi.fluxcord.core.metrics;

import fr.farmvivi.fluxcord.api.metrics.MetricCounter;
import fr.farmvivi.fluxcord.api.metrics.Metrics;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class PrometheusMetricsTest {

    private final PrometheusMetrics metrics = new PrometheusMetrics(false);
    private final Metrics music = metrics.plugin("music-plugin");

    private String page() throws Exception {
        return new String(metrics.scrape(null).body(), StandardCharsets.UTF_8);
    }

    @Test
    void eachKindIsWrittenWithThePluginsName() throws Exception {
        music.counter("tracks_total", "Tracks", "guild").add(2, "g1");
        music.gauge("volume", "Volume").set(40);
        music.gauge("queue_size", "Waiting", reading -> reading.set(7, "g1"), "guild");
        music.histogram("load_seconds", "Loading", new double[]{0.1, 1}).observe(Duration.ofMillis(500));

        String page = page();
        assertTrue(page.contains("fluxcord_music_tracks_total{guild=\"g1\"} 2.0"), page);
        assertTrue(page.contains("fluxcord_music_volume 40.0"), page);
        assertTrue(page.contains("fluxcord_music_queue_size{guild=\"g1\"} 7.0"), page);
        assertTrue(page.contains("fluxcord_music_load_seconds_bucket{le=\"1.0\"} 1"), page);
        assertTrue(page.contains("fluxcord_music_load_seconds_bucket{le=\"0.1\"} 0"), page);
    }

    @Test
    void askingTwiceGivesTheSameMetric() throws Exception {
        music.counter("tracks_total", "Tracks").increment();
        music.counter("tracks_total", "Tracks").increment();

        assertTrue(page().contains("fluxcord_music_tracks_total 2.0"));
    }

    @Test
    void mistakesAreNeverThrownAtThePlugin() throws Exception {
        MetricCounter counter = music.counter("tracks_total", "Tracks", "guild");
        assertDoesNotThrow(() -> counter.increment());
        assertDoesNotThrow(() -> counter.increment("a", "b"));
        assertDoesNotThrow(() -> counter.increment((String) null));
        assertDoesNotThrow(() -> counter.add(-1, "g1"));
        assertDoesNotThrow(() -> music.gauge("tracks_total", "Another kind").set(1));
        assertDoesNotThrow(() -> music.counter("not a name!", "Bad").increment());

        counter.increment("g1");
        assertTrue(page().contains("fluxcord_music_tracks_total{guild=\"g1\"} 1.0"));
    }

    @Test
    void aPluginThatFailsToReadDoesNotHideTheOthers() throws Exception {
        music.gauge("broken", "Broken", reading -> {
            throw new IllegalStateException("no");
        });
        music.gauge("twice", "Twice", reading -> {
            reading.set(1, "g1");
            reading.set(2, "g1");
        }, "guild");
        metrics.plugin("other").gauge("fine", "Fine").set(1);

        String page = page();
        assertTrue(page.contains("fluxcord_other_fine 1.0"), page);
        assertTrue(page.contains("fluxcord_music_twice{guild=\"g1\"} 1.0"), page);
        assertTrue(page().contains("fluxcord_music_twice{guild=\"g1\"} 1.0"), "and again at the next reading");
    }

    @Test
    void theNumberOfSeriesIsBounded() throws Exception {
        MetricCounter counter = music.counter("tracks_total", "Tracks", "title");
        for (int i = 0; i < PrometheusMetrics.MAX_SERIES + 50; i++) {
            counter.increment("title " + i);
        }
        assertEquals(PrometheusMetrics.MAX_SERIES,
                page().lines().filter(line -> line.startsWith("fluxcord_music_tracks_total{")).count());
    }

    @Test
    void releasingAPluginRemovesItsMetricsAndItMayComeBack() throws Exception {
        music.counter("tracks_total", "Tracks").increment();
        metrics.core().counter("commands_total", "Commands").increment();

        metrics.release("music-plugin");
        assertFalse(page().contains("fluxcord_music_"));
        assertTrue(page().contains("fluxcord_commands_total 1.0"));

        music.counter("tracks_total", "Tracks").increment();
        assertTrue(page().contains("fluxcord_music_tracks_total 1.0"));
    }

    @Test
    void theFormatIsTheOneAskedFor() throws Exception {
        assertTrue(metrics.scrape("application/openmetrics-text").contentType().startsWith("application/openmetrics-text"));
        assertTrue(metrics.scrape("text/plain").contentType().startsWith("text/plain"));
    }

    @Test
    void theNameOfAPluginMakesAValidPrefix() {
        assertEquals("fluxcord_ai_audio_", PrometheusMetrics.prefix("ai-audio-plugin"));
        assertEquals("fluxcord_my_thing_", PrometheusMetrics.prefix("My.Thing"));
    }
}
