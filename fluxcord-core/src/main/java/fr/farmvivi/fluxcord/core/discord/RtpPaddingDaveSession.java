package fr.farmvivi.fluxcord.core.discord;

import net.dv8tion.jda.api.audio.dave.DaveSession;

import java.nio.ByteBuffer;

/**
 * Temporary workaround: removes the RTP padding JDA leaves at the end of received voice frames.
 * <p>
 * Discord clients pad some voice packets (RFC 3550, section 5.1: the last byte is the padding length). JDA
 * ignores the padding bit, so the DAVE marker is no longer at the end of the frame; libdave then takes the
 * frame for an unencrypted one and rejects it ({@code Decrypt failed with error code FAILURE}). Measured on
 * 2026-12-19: 8 to 10 % of the received packets were lost, none once the padding was removed.
 * <p>
 * Delete this class when JDA removes the padding itself (discord-jda/JDA#3182). {@code JdaRtpPaddingBugTest}
 * fails on the first JDA version that does. Until then it is harmless: an unpadded frame is left untouched.
 */
final class RtpPaddingDaveSession implements DaveSession {
    /** Both bytes of the marker that ends every DAVE frame (0xFAFA). */
    private static final int MARKER_BYTE = 0xFA;
    private static final int MARKER_LENGTH = 2;

    private final DaveSession delegate;

    RtpPaddingDaveSession(DaveSession delegate) {
        this.delegate = delegate;
    }

    @Override
    public boolean decrypt(MediaType mediaType, long userId, ByteBuffer encrypted, ByteBuffer decrypted) {
        encrypted.limit(encrypted.limit() - paddingLength(encrypted));
        return delegate.decrypt(mediaType, userId, encrypted, decrypted);
    }

    /**
     * The RTP header is out of reach here, so the padding is recognised from its content: it is only reported
     * when a DAVE marker sits right before it.
     *
     * @return the number of padding bytes at the end of the frame, 0 when there are none
     */
    static int paddingLength(ByteBuffer frame) {
        int end = frame.limit();
        int length = frame.remaining();
        if (length <= MARKER_LENGTH) {
            return 0;
        }
        // 250 bytes of padding are 250 times 0xFA and look like a marker. The byte before a real marker is the
        // size of the DAVE trailer, far below 0xFA for audio.
        if (endsWithMarker(frame, end) && unsigned(frame, end - MARKER_LENGTH - 1) != MARKER_BYTE) {
            return 0;
        }
        int padding = unsigned(frame, end - 1);
        boolean markerBeforePadding = padding > 0
                && length - padding >= MARKER_LENGTH
                && endsWithMarker(frame, end - padding);
        return markerBeforePadding ? padding : 0;
    }

    private static boolean endsWithMarker(ByteBuffer frame, int end) {
        return unsigned(frame, end - 1) == MARKER_BYTE && unsigned(frame, end - 2) == MARKER_BYTE;
    }

    private static int unsigned(ByteBuffer frame, int index) {
        return Byte.toUnsignedInt(frame.get(index));
    }

    // Everything below is plain delegation

    @Override
    public int getMaxProtocolVersion() {
        return delegate.getMaxProtocolVersion();
    }

    @Override
    public int getMaxEncryptedFrameSize(MediaType type, int frameSize) {
        return delegate.getMaxEncryptedFrameSize(type, frameSize);
    }

    @Override
    public int getMaxDecryptedFrameSize(MediaType type, long userId, int frameSize) {
        return delegate.getMaxDecryptedFrameSize(type, userId, frameSize);
    }

    @Override
    public void assignSsrcToCodec(Codec codec, int ssrc) {
        delegate.assignSsrcToCodec(codec, ssrc);
    }

    @Override
    public boolean encrypt(MediaType mediaType, int ssrc, ByteBuffer data, ByteBuffer encrypted) {
        return delegate.encrypt(mediaType, ssrc, data, encrypted);
    }

    @Override
    public void addUser(long userId) {
        delegate.addUser(userId);
    }

    @Override
    public void removeUser(long userId) {
        delegate.removeUser(userId);
    }

    @Override
    public void initialize() {
        delegate.initialize();
    }

    @Override
    public void destroy() {
        delegate.destroy();
    }

    @Override
    public void onSelectProtocolAck(int protocolVersion) {
        delegate.onSelectProtocolAck(protocolVersion);
    }

    @Override
    public void onDaveProtocolPrepareTransition(int transitionId, int protocolVersion) {
        delegate.onDaveProtocolPrepareTransition(transitionId, protocolVersion);
    }

    @Override
    public void onDaveProtocolExecuteTransition(int transitionId) {
        delegate.onDaveProtocolExecuteTransition(transitionId);
    }

    @Override
    public void onDaveProtocolPrepareEpoch(long epoch, int protocolVersion) {
        delegate.onDaveProtocolPrepareEpoch(epoch, protocolVersion);
    }

    @Override
    public void onDaveProtocolMLSExternalSenderPackage(ByteBuffer externalSenderPackage) {
        delegate.onDaveProtocolMLSExternalSenderPackage(externalSenderPackage);
    }

    @Override
    public void onMLSProposals(ByteBuffer proposals) {
        delegate.onMLSProposals(proposals);
    }

    @Override
    public void onMLSPrepareCommitTransition(int transitionId, ByteBuffer commit) {
        delegate.onMLSPrepareCommitTransition(transitionId, commit);
    }

    @Override
    public void onMLSWelcome(int transitionId, ByteBuffer welcome) {
        delegate.onMLSWelcome(transitionId, welcome);
    }
}
