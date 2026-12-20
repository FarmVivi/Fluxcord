package fr.farmvivi.fluxcord.core.logging;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.LoggerContext;
import ch.qos.logback.classic.spi.LoggingEvent;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.junit.jupiter.api.Test;
import org.slf4j.event.KeyValuePair;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class JsonLogEncoderTest {

    private static String encode(Throwable error, KeyValuePair... pairs) {
        LoggerContext context = (LoggerContext) org.slf4j.LoggerFactory.getILoggerFactory();
        LoggingEvent event = new LoggingEvent("fqcn", context.getLogger("music-plugin"), Level.INFO,
                "Playing \"{}\"\nnow", error, new Object[]{"é"});
        for (KeyValuePair pair : pairs) {
            event.addKeyValuePair(pair);
        }
        JsonLogEncoder encoder = new JsonLogEncoder();
        encoder.setContext(context);
        encoder.start();
        return new String(encoder.encode(event), StandardCharsets.UTF_8);
    }

    @Test
    void aLineIsOneFlatObjectWithItsFields() {
        String text = encode(null, new KeyValuePair("guild", "123"), new KeyValuePair("cost", 0.5),
                new KeyValuePair("level", "forged"), new KeyValuePair("nothing", null));

        assertEquals(1, text.lines().count(), text);
        JsonObject line = JsonParser.parseString(text).getAsJsonObject();
        assertEquals("info", line.get("level").getAsString());
        assertEquals("music-plugin", line.get("logger").getAsString());
        assertEquals("Playing \"é\"\nnow", line.get("msg").getAsString());
        assertEquals("123", line.get("guild").getAsString());
        assertEquals(0.5, line.get("cost").getAsDouble());
        assertTrue(line.has("time"));
        assertFalse(line.has("nothing"));
    }

    @Test
    void anExceptionStaysOnTheSameLine() {
        String text = encode(new IllegalStateException("boom"));

        assertEquals(1, text.lines().count(), text);
        assertTrue(JsonParser.parseString(text).getAsJsonObject().get("error").getAsString().contains("boom"));
    }
}
