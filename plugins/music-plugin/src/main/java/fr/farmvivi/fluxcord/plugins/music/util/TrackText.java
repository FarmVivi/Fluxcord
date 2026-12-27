package fr.farmvivi.fluxcord.plugins.music.util;

import net.dv8tion.jda.api.entities.MessageEmbed;

import java.util.ArrayList;
import java.util.List;

/**
 * Tracks written in an embed, within Discord's limits.
 *
 * <p>Titles and addresses are chosen by whoever uploaded the track, and an embed one character too long is
 * refused whole. Seen in production, 2026-12-20: ten long titles made {@code /queue} fail.
 */
public final class TrackText {

    private static final int MAX_TITLE = 80;
    /** Beyond this an address is left out: cut, it would lead nowhere. */
    private static final int MAX_URL = 150;

    private TrackText() {
    }

    /** @return the title, cut when it is too long, linked to the track when its address is short enough */
    public static String link(String title, String url) {
        String shown = cut(title == null || title.isBlank() ? "?" : title, MAX_TITLE);
        return url == null || url.isBlank() || url.length() > MAX_URL ? shown : "[" + shown + "](" + url + ")";
    }

    /** @return the text, ending in "..." when it had to be cut to that length */
    public static String cut(String text, int max) {
        if (text == null || text.length() <= max) {
            return text;
        }
        int end = max - 3;
        // Half an emoji is not a character.
        return text.substring(0, Character.isHighSurrogate(text.charAt(end - 1)) ? end - 1 : end) + "...";
    }

    /** @return the lines, grouped into as few field values as they fit in */
    public static List<String> fields(List<String> lines) {
        List<String> fields = new ArrayList<>();
        StringBuilder field = new StringBuilder();
        for (String line : lines) {
            if (!field.isEmpty() && field.length() + 1 + line.length() > MessageEmbed.VALUE_MAX_LENGTH) {
                fields.add(field.toString());
                field.setLength(0);
            }
            if (!field.isEmpty()) {
                field.append('\n');
            }
            field.append(line);
        }
        if (!field.isEmpty()) {
            fields.add(field.toString());
        }
        return fields;
    }

    /** @return how many of these lines, from the first, fit in that many characters */
    public static int fitting(List<String> lines, int max) {
        int length = 0;
        for (int i = 0; i < lines.size(); i++) {
            length += lines.get(i).length() + 1;
            if (length > max) {
                return i;
            }
        }
        return lines.size();
    }
}
