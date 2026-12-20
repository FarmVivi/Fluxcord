package fr.farmvivi.fluxcord.plugins.aiaudio.memory;

/**
 * One lasting thing the bot knows, as a short sentence.
 *
 * @param timestampMs when it was written, epoch milliseconds
 * @param text        the sentence
 * @param asked       true when somebody asked for it to be remembered, so only a person may take it back;
 *                    false when the bot picked it up by itself and may correct it
 */
public record Note(long timestampMs, String text, boolean asked) {
}
