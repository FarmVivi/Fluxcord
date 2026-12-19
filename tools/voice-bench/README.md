# Voice bench

Counts the voice packets lost by a given JDA + JDAVE pair on a real Discord channel. Run it before upgrading
either of them: unit tests cannot see a voice regression (JDAVE 0.1.9 passed them all and decrypted nothing).

Linux x86-64, JDK 25. Not a module of the root pom: the normal build ignores it.

```bash
cd tools/voice-bench
mvn -B -ntp clean package -Djda.version=6.8.0 -Djdave.version=0.1.8

cd ../../fluxcord-core/run      # the token is read from config.yml there
B=../../tools/voice-bench/target
java --enable-native-access=ALL-UNNAMED -cp "$B/classes:$B/lib/*" VoiceBench <your Discord user id>
```

1. Make sure no other bot runs with this token.
2. Join a voice channel, start the bench and talk for about a minute. The bot joins twice, 28 s each time. A short
   tone at the start of each join proves that sending works.
3. Read the last line:

| Field | Meaning | Healthy |
| --- | --- | --- |
| `received` | voice packets received | several hundred |
| `rejected` | packets the DAVE library refused to decrypt | 0 |
| `padded` | packets still carrying RTP padding; they are lost unless something removes it | 0 once JDA is fixed |
| `decoded` | packets turned into sound | equal to `received` |

`padded` is not 0 with JDA 6.8.0 and earlier: the bench talks to JDAVE directly, without the bot's
`RtpPaddingDaveSession` workaround. Reference on 2026-12-19, JDA 6.8.0 and JDAVE 0.1.8: 5.4 % rejected, at
least 8.3 % lost.
