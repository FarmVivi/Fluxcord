package fr.farmvivi.fluxcord.core.discord;

import net.dv8tion.jda.api.JDAInfo;
import net.dv8tion.jda.internal.audio.AudioEncryption;
import net.dv8tion.jda.internal.audio.CryptoAdapter;
import net.dv8tion.jda.internal.utils.ResizingByteBuffer;
import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Alarm, not a feature test: it passes as long as JDA has the bug {@link RtpPaddingDaveSession} works around,
 * and fails on the first JDA version that fixes it (discord-jda/JDA#3182).
 */
class JdaRtpPaddingBugTest {
    private static final int RTP_HEADER = 12;
    private static final byte VERSION_2_WITH_PADDING = (byte) 0xA0;

    @Test
    void jdaStillLeavesTheRtpPaddingInPlace() {
        byte[] voice = {10, 20, 30, 40, 50};
        byte[] padding = {3, 3, 3};
        CryptoAdapter crypto = CryptoAdapter.getAdapter(AudioEncryption.AEAD_AES256_GCM_RTPSIZE, new byte[32]);

        ResizingByteBuffer packet = new ResizingByteBuffer(ByteBuffer.allocate(256));
        packet.buffer().put(VERSION_2_WITH_PADDING).put(new byte[RTP_HEADER - 1]);
        crypto.encrypt(packet, ByteBuffer.allocate(8).put(voice).put(padding).flip());
        ByteBuffer received = packet.buffer();
        received.position(RTP_HEADER);

        ResizingByteBuffer decrypted = new ResizingByteBuffer(ByteBuffer.allocate(256));
        crypto.decrypt((short) 0, 42L, received, decrypted);

        assertEquals(voice.length + padding.length, decrypted.buffer().remaining(),
                "Good news: JDA " + JDAInfo.VERSION + " now removes the RTP padding itself. Delete "
                        + "RtpPaddingDaveSession, its test and this one, give JDaveSessionFactory straight to "
                        + "AudioModuleConfig in JDADiscordAPI, then check real voice with tools/voice-bench.");
    }
}
