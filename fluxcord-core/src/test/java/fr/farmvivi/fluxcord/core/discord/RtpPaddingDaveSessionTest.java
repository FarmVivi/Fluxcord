package fr.farmvivi.fluxcord.core.discord;

import net.dv8tion.jda.api.audio.dave.DaveSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RtpPaddingDaveSessionTest {
    private static final long USER = 42L;

    /** A DAVE frame as seen on the wire: ciphertext, trailer size (0x0d), marker. */
    private static byte[] daveFrame() {
        byte[] frame = new byte[80];
        Arrays.fill(frame, (byte) 0x5c);
        frame[77] = 0x0d;
        frame[78] = (byte) 0xFA;
        frame[79] = (byte) 0xFA;
        return frame;
    }

    private static byte[] padded(byte[] frame, int padding) {
        byte[] result = Arrays.copyOf(frame, frame.length + padding);
        Arrays.fill(result, frame.length, result.length, (byte) padding);
        return result;
    }

    /** Runs the frame through the wrapper and returns what the real session was given to decrypt. */
    private static byte[] seenByDelegate(byte[] frame) {
        List<byte[]> seen = new ArrayList<>();
        DaveSession delegate = (DaveSession) Proxy.newProxyInstance(DaveSession.class.getClassLoader(),
                new Class<?>[]{DaveSession.class}, (proxy, method, args) -> {
                    ByteBuffer encrypted = (ByteBuffer) args[2];
                    byte[] bytes = new byte[encrypted.remaining()];
                    encrypted.get(bytes);
                    seen.add(bytes);
                    return true;
                });
        // JDA hands over a direct buffer whose position is past the RTP header extension
        ByteBuffer encrypted = ByteBuffer.allocateDirect(frame.length + 8);
        encrypted.position(8);
        encrypted.put(frame).position(8);

        assertTrue(new RtpPaddingDaveSession(delegate)
                .decrypt(DaveSession.MediaType.AUDIO, USER, encrypted, ByteBuffer.allocateDirect(512)));
        assertEquals(1, seen.size());
        return seen.getFirst();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 5, 80, 249, 250, 251, 255})
    void removesThePadding(int padding) {
        assertArrayEquals(daveFrame(), seenByDelegate(padded(daveFrame(), padding)));
    }

    @Test
    void leavesAnUnpaddedFrameUntouched() {
        assertArrayEquals(daveFrame(), seenByDelegate(daveFrame()));
    }

    @Test
    void leavesFramesWithoutMarkerUntouched() {
        byte[] opusSilence = {(byte) 0xF8, (byte) 0xFF, (byte) 0xFE};
        byte[] endsLikePadding = {1, 2, 3, 4, 2, 2};
        for (byte[] frame : List.of(opusSilence, endsLikePadding, new byte[0], new byte[]{1}, new byte[]{0, 0, 0})) {
            assertArrayEquals(frame, seenByDelegate(frame));
        }
    }

    @Test
    void forwardsEveryOtherCallUnchanged() throws ReflectiveOperationException {
        List<String> calls = new ArrayList<>();
        List<Object[]> arguments = new ArrayList<>();
        DaveSession delegate = (DaveSession) Proxy.newProxyInstance(DaveSession.class.getClassLoader(),
                new Class<?>[]{DaveSession.class}, (proxy, method, args) -> {
                    calls.add(method.getName());
                    arguments.add(args);
                    return sample(method.getReturnType());
                });
        DaveSession session = new RtpPaddingDaveSession(delegate);

        for (Method method : DaveSession.class.getMethods()) {
            if (method.getName().equals("decrypt")) {
                continue;
            }
            calls.clear();
            arguments.clear();
            Object[] args = Arrays.stream(method.getParameterTypes()).map(RtpPaddingDaveSessionTest::sample).toArray();
            Object result;
            try {
                result = method.invoke(session, args);
            } catch (InvocationTargetException e) {
                throw new AssertionError(method + " failed", e.getCause());
            }
            assertEquals(List.of(method.getName()), calls);
            assertArrayEquals(args, arguments.getFirst() == null ? new Object[0] : arguments.getFirst());
            assertEquals(sample(method.getReturnType()), result);
        }
    }

    private static Object sample(Class<?> type) {
        if (type == int.class) return 7;
        if (type == long.class) return USER;
        if (type == boolean.class) return true;
        if (type == ByteBuffer.class) return ByteBuffer.wrap(new byte[]{1, 2, 3});
        if (type.isEnum()) return type.getEnumConstants()[0];
        return null;
    }
}
