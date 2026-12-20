package fr.farmvivi.fluxcord.core.logging;

import ch.qos.logback.classic.pattern.ThrowableProxyConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.encoder.EncoderBase;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import org.slf4j.event.KeyValuePair;

import java.nio.charset.StandardCharsets;

/**
 * One JSON object per line, flat, for whatever collects the logs.
 *
 * <p>Logback has an encoder of its own, but it puts the fields of a line in a list of one-field objects, which Loki
 * and the like cannot read by name. Here {@code logger.atInfo().addKeyValue("guild", id)} is simply
 * {@code "guild": "..."} next to the message. The diagnostic context (MDC) is written the same way.
 */
public class JsonLogEncoder extends EncoderBase<ILoggingEvent> {

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private final ThrowableProxyConverter stackTrace = new ThrowableProxyConverter();

    @Override
    public void start() {
        stackTrace.start();
        super.start();
    }

    @Override
    public void stop() {
        stackTrace.stop();
        super.stop();
    }

    @Override
    public byte[] headerBytes() {
        return new byte[0];
    }

    @Override
    public byte[] footerBytes() {
        return new byte[0];
    }

    @Override
    public byte[] encode(ILoggingEvent event) {
        JsonObject line = new JsonObject();
        line.addProperty("time", event.getInstant().toString());
        line.addProperty("level", event.getLevel().toString().toLowerCase(java.util.Locale.ROOT));
        line.addProperty("logger", event.getLoggerName());
        line.addProperty("thread", event.getThreadName());
        line.addProperty("msg", event.getFormattedMessage());
        if (event.getThrowableProxy() != null) {
            line.addProperty("error", stackTrace.convert(event));
        }
        event.getMDCPropertyMap().forEach((key, value) -> add(line, key, value));
        if (event.getKeyValuePairs() != null) {
            for (KeyValuePair pair : event.getKeyValuePairs()) {
                add(line, pair.key, pair.value);
            }
        }
        return (GSON.toJson(line) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    /** A field of the line itself always wins: what somebody logs must not be able to pass for its level. */
    private static void add(JsonObject line, String key, Object value) {
        if (key == null || line.has(key)) {
            return;
        }
        switch (value) {
            case null -> { }
            case Double number when number.isNaN() || number.isInfinite() -> line.addProperty(key, number.toString());
            case Float number when number.isNaN() || number.isInfinite() -> line.addProperty(key, number.toString());
            case Number number -> line.addProperty(key, number);
            case Boolean bool -> line.addProperty(key, bool);
            default -> line.addProperty(key, value.toString());
        }
    }
}
