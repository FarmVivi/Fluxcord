import club.minnced.discord.jdave.interop.JDaveSessionFactory;
import net.dv8tion.jda.api.JDA;
import net.dv8tion.jda.api.JDABuilder;
import net.dv8tion.jda.api.JDAInfo;
import net.dv8tion.jda.api.audio.AudioModuleConfig;
import net.dv8tion.jda.api.audio.AudioReceiveHandler;
import net.dv8tion.jda.api.audio.AudioSendHandler;
import net.dv8tion.jda.api.audio.UserAudio;
import net.dv8tion.jda.api.audio.dave.DaveSession;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.requests.GatewayIntent;
import net.dv8tion.jda.api.utils.MemberCachePolicy;
import net.dv8tion.jda.api.utils.cache.CacheFlag;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Joins the voice channel of a given user, listens, and counts what the JDA + JDAVE pair under test loses.
 * Usage and reading of the results: see README.md.
 */
public class VoiceBench {
    private static final AtomicInteger received = new AtomicInteger();
    private static final AtomicInteger rejected = new AtomicInteger();
    /** Still encrypted because of RTP padding, whether the library rejected the frame or let it through. */
    private static final AtomicInteger padded = new AtomicInteger();
    private static final AtomicInteger decoded = new AtomicInteger();
    private static final AtomicInteger toneFrames = new AtomicInteger();

    public static void main(String[] args) throws Exception {
        if (args.length < 1) {
            System.err.println("Usage: VoiceBench <userId> [secondsPerJoin=28] [joins=2]");
            System.exit(2);
        }
        long userId = Long.parseUnsignedLong(args[0]);
        int seconds = args.length > 1 ? Integer.parseInt(args[1]) : 28;
        int joins = args.length > 2 ? Integer.parseInt(args[2]) : 2;

        JDaveSessionFactory jdave = new JDaveSessionFactory();
        JDA jda = JDABuilder.createLight(readToken(), GatewayIntent.GUILD_VOICE_STATES)
                .enableCache(CacheFlag.VOICE_STATE)
                .setMemberCachePolicy(MemberCachePolicy.VOICE)
                .setAudioModuleConfig(new AudioModuleConfig().withDaveSessionFactory((callbacks, self, channel) ->
                        counting(jdave.createDaveSession(callbacks, self, channel))))
                .build().awaitReady();
        int exitCode = 0;
        AudioChannelUnion channel = findChannel(jda, userId);
        if (channel == null) {
            System.out.println("RESULT user not in a voice channel");
            exitCode = 3;
        } else {
            listen(channel, seconds, joins);
            int total = received.get();
            int lost = Math.max(rejected.get(), padded.get());
            System.out.printf("RESULT JDA=%s received=%d rejected=%d padded=%d decoded=%d lost=%.1f%%%n",
                    JDAInfo.VERSION, total, rejected.get(), padded.get(), decoded.get(), 100.0 * lost / Math.max(1, total));
        }
        jda.shutdown();
        if (!jda.awaitShutdown(Duration.ofSeconds(8))) {
            jda.shutdownNow();
        }
        System.exit(exitCode);
    }

    private static void listen(AudioChannelUnion channel, int seconds, int joins) throws InterruptedException {
        var audio = channel.getGuild().getAudioManager();
        audio.setReceivingHandler(new AudioReceiveHandler() {
            @Override
            public boolean canReceiveUser() {
                return true;
            }

            @Override
            public void handleUserAudio(UserAudio userAudio) {
                decoded.incrementAndGet();
            }
        });
        audio.setSendingHandler(new Tone());
        for (int join = 1; join <= joins; join++) {
            audio.openAudioConnection(channel);
            for (int i = 0; i < 300 && !audio.isConnected(); i++) {
                Thread.sleep(50);
            }
            Thread.sleep(1500);
            toneFrames.set(25);
            Thread.sleep(seconds * 1000L);
            System.out.printf("JOIN %d connected=%s received=%d rejected=%d padded=%d%n",
                    join, audio.isConnected(), received.get(), rejected.get(), padded.get());
            audio.closeAudioConnection();
            Thread.sleep(2500);
        }
    }

    private static DaveSession counting(DaveSession session) {
        return (DaveSession) Proxy.newProxyInstance(VoiceBench.class.getClassLoader(), new Class<?>[]{DaveSession.class},
                (proxy, method, args) -> {
                    boolean decrypt = method.getName().equals("decrypt");
                    if (decrypt) {
                        received.incrementAndGet();
                        if (markerHiddenByPadding((ByteBuffer) args[2])) {
                            padded.incrementAndGet();
                        }
                    }
                    try {
                        Object result = method.invoke(session, args);
                        if (decrypt && !(Boolean) result) {
                            rejected.incrementAndGet();
                        }
                        return result;
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static boolean markerHiddenByPadding(ByteBuffer frame) {
        int end = frame.limit();
        int length = frame.remaining();
        if (length < 3 || marker(frame, end)) {
            return false;
        }
        int padding = Byte.toUnsignedInt(frame.get(end - 1));
        return padding > 0 && length - padding >= 2 && marker(frame, end - padding);
    }

    private static boolean marker(ByteBuffer frame, int end) {
        return frame.get(end - 1) == (byte) 0xFA && frame.get(end - 2) == (byte) 0xFA;
    }

    private static AudioChannelUnion findChannel(JDA jda, long userId) throws InterruptedException {
        for (int i = 0; i < 120; i++) {
            for (Guild guild : jda.getGuilds()) {
                Member member = guild.getMemberById(userId);
                if (member != null && member.getVoiceState() != null && member.getVoiceState().getChannel() != null) {
                    return member.getVoiceState().getChannel();
                }
            }
            Thread.sleep(500);
        }
        return null;
    }

    /** Reads discord.token from the config.yml of the working directory. Never print it. */
    private static String readToken() throws IOException {
        boolean discord = false;
        for (String line : Files.readAllLines(Path.of("config.yml"))) {
            if (!line.isBlank() && !Character.isWhitespace(line.charAt(0)) && line.charAt(0) != '#') {
                discord = line.startsWith("discord:");
            } else if (discord && line.strip().startsWith("token:")) {
                return line.substring(line.indexOf(':') + 1).strip().replaceAll("^[\"']|[\"']$", "");
            }
        }
        throw new IllegalStateException("No discord.token in config.yml: run from fluxcord-core/run");
    }

    /** Half a second of 440 Hz: proves that sending works too. */
    private static final class Tone implements AudioSendHandler {
        private int sample;

        @Override
        public boolean canProvide() {
            return toneFrames.get() > 0;
        }

        @Override
        public ByteBuffer provide20MsAudio() {
            toneFrames.decrementAndGet();
            ByteBuffer frame = ByteBuffer.allocate(3840);
            for (int i = 0; i < 960; i++, sample++) {
                short value = (short) (3000 * Math.sin(2 * Math.PI * 440 * sample / 48000));
                frame.putShort(value).putShort(value);
            }
            return frame.flip();
        }
    }
}
