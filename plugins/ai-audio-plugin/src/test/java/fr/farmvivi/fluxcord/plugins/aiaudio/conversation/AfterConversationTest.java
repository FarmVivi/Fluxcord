package fr.farmvivi.fluxcord.plugins.aiaudio.conversation;

import fr.farmvivi.fluxcord.plugins.aiaudio.memory.NoteTaker;
import fr.farmvivi.fluxcord.plugins.aiaudio.memory.Turn;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class AfterConversationTest {

    private final NoteTaker taker = mock(NoteTaker.class);
    private final ScheduledExecutorService worker = mock(ScheduledExecutorService.class);
    private final List<Turn> roomsRead = new ArrayList<>();
    /** What was scheduled, with its delay: a test runs it itself instead of waiting. */
    private final List<Runnable> scheduled = new ArrayList<>();
    private final List<Long> delays = new ArrayList<>();
    private AfterConversation after;

    @BeforeEach
    void setUp() {
        when(worker.schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS))).thenAnswer(call -> {
            scheduled.add(call.getArgument(0));
            delays.add(call.getArgument(1));
            return mock(ScheduledFuture.class);
        });
        after = new AfterConversation(LoggerFactory.getLogger("test"), taker, roomsRead::add, () -> "bot",
                Locale.FRANCE, worker);
    }

    private static Turn turn(String userId, String text) {
        return new Turn(1, userId, userId, "g1", "S", "c1", "C", text);
    }

    @Test
    void theWholeConversationIsLookedAtOnceItIsQuiet() {
        after.said(turn("u1", "salut"));
        after.said(turn("bot", "salut !"));
        assertEquals(List.of(AfterConversation.QUIET_MS, AfterConversation.QUIET_MS), delays);

        scheduled.getLast().run();

        verify(taker).learn(eq(List.of(turn("u1", "salut"), turn("bot", "salut !"))), eq("bot"), eq(Locale.FRANCE),
                anyLong(), any());
        assertEquals(1, roomsRead.size());
    }

    @Test
    void aLongConversationDoesNotWaitForQuiet() {
        for (int i = 0; i < AfterConversation.MAX_TURNS; i++) {
            after.said(turn("u1", "phrase " + i));
        }
        assertEquals(0L, delays.getLast());
    }

    @Test
    void aGreetingNobodyAnsweredTeachesNothing() {
        after.said(turn("bot", "salut Alex"));
        scheduled.getLast().run();

        verifyNoInteractions(taker);
    }

    @Test
    void whatIsWaitingIsDroppedWhenSomebodyAsksToBeForgotten() {
        after.said(turn("u1", "un secret"));
        after.forget();
        scheduled.getLast().run();

        verifyNoInteractions(taker);
    }

    @Test
    void workAlreadyStartedIsThrownAwayToo() {
        after.said(turn("u1", "un secret"));
        scheduled.getLast().run();
        ArgumentCaptor<BooleanSupplier> valid = ArgumentCaptor.forClass(BooleanSupplier.class);
        verify(taker).learn(any(), any(), any(), anyLong(), valid.capture());
        assertTrue(valid.getValue().getAsBoolean());

        after.forget();

        assertFalse(valid.getValue().getAsBoolean());
    }
}
