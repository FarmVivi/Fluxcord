package fr.farmvivi.fluxcord.plugins.aiaudio;

import fr.farmvivi.fluxcord.api.metrics.MetricCounter;
import fr.farmvivi.fluxcord.api.metrics.MetricHistogram;
import fr.farmvivi.fluxcord.api.metrics.Metrics;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn;
import fr.farmvivi.fluxcord.plugins.aiaudio.realtime.RealtimeProtocol;
import org.slf4j.Logger;

import java.time.Duration;
import java.util.Locale;

/**
 * What the voice agent costs and how it behaves, for a dashboard and for the log.
 *
 * <p>The two say different things on purpose. The metrics are totals per server, channel and model, cheap to keep for
 * months. Who asked is in the log line only: one series per person would never stop growing, and would be a history of
 * who talks to the bot and when. Neither ever holds what was said.
 */
public class VoiceMetrics {

    private final Logger logger;
    private final AiSettings.Prices prices;
    private final String model;

    private final MetricCounter tokens;
    private final MetricCounter cost;
    private final MetricCounter replies;
    private final MetricCounter sessions;
    private final MetricCounter errors;
    private final MetricCounter compactions;
    private final MetricHistogram sessionDuration;
    private final MetricHistogram firstWords;
    private final MetricCounter sentences;
    private final MetricHistogram transcription;

    /**
     * @param metrics the plugin's metrics
     * @param prices  what the hosted service charges
     * @param model   the hosted model
     */
    public VoiceMetrics(Metrics metrics, Logger logger, AiSettings.Prices prices, String model) {
        this.logger = logger;
        this.prices = prices;
        this.model = model == null || model.isBlank() ? "unknown" : model;
        tokens = metrics.counter("tokens_total", "Tokens billed by the hosted voice service",
                "guild", "channel", "model", "kind");
        cost = metrics.counter("cost_dollars_total",
                "Estimated cost of the hosted voice service, from the prices in the configuration",
                "guild", "channel", "model");
        replies = metrics.counter("replies_total", "Answers billed by the hosted voice service",
                "guild", "channel", "model");
        sessions = metrics.counter("sessions_total", "Sessions opened with the hosted voice service",
                "guild", "channel", "model");
        errors = metrics.counter("errors_total", "Failures of the hosted voice service, by reason", "model", "reason");
        compactions = metrics.counter("compactions_total",
                "Sessions reopened with their history as text, so as not to pay for old audio again", "guild", "model");
        sessionDuration = metrics.histogram("session_duration_seconds", "How long sessions stay open",
                new double[]{5, 15, 30, 60, 120, 300, 600, 900}, "model");
        firstWords = metrics.histogram("first_words_seconds", "From the request to the first sound of the answer",
                new double[]{0.25, 0.5, 0.75, 1, 1.5, 2, 3, 5, 10}, "model");
        sentences = metrics.counter("transcriptions_total",
                "Sentences heard by the transcriber, by outcome (text, nothing, error)", "guild", "outcome");
        transcription = metrics.histogram("transcription_seconds", "How long transcribing a sentence takes", null);
    }

    /**
     * One answer was billed.
     *
     * @param asker who it was for, and where; null when nobody in particular
     */
    public void billed(RealtimeProtocol.Event.Usage usage, Turn asker) {
        String guild = asker == null ? "" : text(asker.guildId());
        String channel = asker == null ? "" : text(asker.channelId());
        double dollars = prices.of(usage);
        // Cached tokens are part of the input ones, and the service does not say of which kind.
        long cachedText = Math.min(usage.cached(), usage.textIn());
        tokens.add(usage.textIn() - cachedText, guild, channel, model, "text_in");
        tokens.add(usage.audioIn() - Math.min(usage.cached() - cachedText, usage.audioIn()), guild, channel, model,
                "audio_in");
        tokens.add(usage.cached(), guild, channel, model, "cached_in");
        tokens.add(usage.textOut(), guild, channel, model, "text_out");
        tokens.add(usage.audioOut(), guild, channel, model, "audio_out");
        cost.add(dollars, guild, channel, model);
        replies.increment(guild, channel, model);

        logger.atInfo()
                .addKeyValue("event", "voice_reply_billed")
                .addKeyValue("guild", guild)
                .addKeyValue("guild_name", asker == null ? "" : text(asker.guildName()))
                .addKeyValue("channel", channel)
                .addKeyValue("channel_name", asker == null ? "" : text(asker.channelName()))
                .addKeyValue("user", asker == null ? "" : text(asker.userId()))
                .addKeyValue("user_name", asker == null ? "" : text(asker.speaker()))
                .addKeyValue("model", model)
                .addKeyValue("text_in", usage.textIn())
                .addKeyValue("audio_in", usage.audioIn())
                .addKeyValue("cached_in", usage.cached())
                .addKeyValue("text_out", usage.textOut())
                .addKeyValue("audio_out", usage.audioOut())
                .addKeyValue("cost_dollars", Math.round(dollars * 1e6) / 1e6)
                .log("Voice reply billed");
    }

    public void sessionOpened(String guildId, String channelId) {
        sessions.increment(text(guildId), text(channelId), model);
    }

    public void sessionClosed(Duration open) {
        sessionDuration.observe(open, model);
    }

    /** A session was reopened with its history as text. */
    public void compacted(String guildId) {
        compactions.increment(text(guildId), model);
    }

    /** @param waited from the request to the first sound */
    public void firstWords(Duration waited) {
        firstWords.observe(waited, model);
    }

    /** @param message what the service said, of which only the kind is kept */
    public void failed(String message) {
        errors.increment(model, reason(message));
    }

    /**
     * @param outcome {@code text}, {@code nothing} or {@code error}
     * @param took    how long the transcriber took
     */
    public void transcribed(String guildId, String outcome, Duration took) {
        sentences.increment(text(guildId), outcome);
        transcription.observe(took);
    }

    /** A short list, so that an alert can be set on one of them: no credit left is not a network failure. */
    static String reason(String message) {
        String text = message == null ? "" : message.toLowerCase(Locale.ROOT);
        if (text.contains("credit") || text.contains("billing") || text.contains("insufficient_quota")) {
            return "no_credit";
        }
        if (text.contains("quota") || text.contains("rate limit") || text.contains("resource_exhausted")
                || text.contains("429")) {
            return "rate_limit";
        }
        if (text.contains("api key") || text.contains("unauthorized") || text.contains("permission")) {
            return "refused";
        }
        return text.contains("connection") ? "connection" : "other";
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }
}
