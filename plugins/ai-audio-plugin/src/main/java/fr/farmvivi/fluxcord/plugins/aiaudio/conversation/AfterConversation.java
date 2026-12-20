package fr.farmvivi.fluxcord.plugins.aiaudio.conversation;

import fr.farmvivi.fluxcord.plugins.aiaudio.memory.NoteTaker;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn;
import org.slf4j.Logger;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * What is done once people have finished talking with the bot: its notes, and its mood.
 *
 * <p>Both ways of holding a conversation hand over each thing said to the bot and each of its answers. Nothing
 * happens until the channel has been quiet with it for a while, because the local model that does this work is the
 * one that transcribes: asking it in the middle of a conversation would make the next sentence wait.
 *
 * <p>Only what was said <em>to</em> the bot comes here. What people say to each other is never noted.
 */
public class AfterConversation {

    /** How long after the last exchange the conversation is looked back on. */
    static final long QUIET_MS = 45_000;

    /** A conversation longer than this is looked at in parts, so that no request grows without limit. */
    static final int MAX_TURNS = 40;

    private final Logger logger;
    private final NoteTaker taker;
    private final Consumer<Turn> readTheRoom;
    private final Supplier<String> botUserId;
    private final Locale language;
    private final ScheduledExecutorService worker;

    private final Map<String, List<Turn>> pending = new HashMap<>();
    private final Map<String, ScheduledFuture<?>> timers = new HashMap<>();
    /** Changes whenever somebody asks to be forgotten, so that work already started is thrown away. */
    private final AtomicInteger generation = new AtomicInteger();

    /**
     * @param taker       writes the notes
     * @param readTheRoom moves the mood of the channel a turn was said in
     * @param botUserId   the bot's own id, resolved when needed because it is unknown before Discord answers
     * @param worker      where the work runs, one thing at a time; shut down with this object
     */
    public AfterConversation(Logger logger, NoteTaker taker, Consumer<Turn> readTheRoom, Supplier<String> botUserId,
                             Locale language, ScheduledExecutorService worker) {
        this.logger = logger;
        this.taker = taker;
        this.readTheRoom = readTheRoom;
        this.botUserId = botUserId;
        this.language = language;
        this.worker = worker;
    }

    /** One thing said to the bot, or by it. */
    public synchronized void said(Turn turn) {
        if (turn == null || turn.userId() == null || turn.guildId() == null || turn.channelId() == null
                || turn.text() == null || turn.text().isBlank() || worker.isShutdown()) {
            return;
        }
        String channel = turn.channelId();
        List<Turn> turns = pending.computeIfAbsent(channel, id -> new ArrayList<>());
        turns.add(turn);
        ScheduledFuture<?> timer = timers.remove(channel);
        if (timer != null) {
            timer.cancel(false);
        }
        timers.put(channel, worker.schedule(() -> lookBack(channel),
                turns.size() >= MAX_TURNS ? 0 : QUIET_MS, TimeUnit.MILLISECONDS));
    }

    /**
     * Drops what has not been looked at yet, in every channel.
     *
     * <p>To be called when somebody asks to be forgotten: noting a minute later what they had just said would
     * undo it.
     */
    public synchronized void forget() {
        generation.incrementAndGet();
        pending.clear();
        timers.values().forEach(timer -> timer.cancel(false));
        timers.clear();
    }

    private void lookBack(String channel) {
        List<Turn> turns;
        int asOf;
        synchronized (this) {
            turns = pending.remove(channel);
            timers.remove(channel);
            asOf = generation.get();
        }
        String us = botUserId.get();
        if (turns == null || turns.stream().allMatch(turn -> turn.userId().equals(us))) {
            return;
        }
        try {
            readTheRoom.accept(turns.getLast());
            taker.learn(turns, us, language, System.currentTimeMillis(), () -> generation.get() == asOf);
        } catch (RuntimeException e) {
            logger.warn("Could not look back on a conversation: {}", e.getMessage());
        }
    }

    /** Stops, without looking at what is left. Safe to call twice. */
    public void shutdown() {
        forget();
        worker.shutdownNow();
    }
}
