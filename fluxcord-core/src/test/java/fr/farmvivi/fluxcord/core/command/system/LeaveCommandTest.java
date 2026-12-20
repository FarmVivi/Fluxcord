package fr.farmvivi.fluxcord.core.command.system;

import fr.farmvivi.fluxcord.api.command.CommandContext;
import fr.farmvivi.fluxcord.api.command.CommandResult;
import fr.farmvivi.fluxcord.core.language.SimpleLanguageManager;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.GuildVoiceState;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.unions.AudioChannelUnion;
import net.dv8tion.jda.api.managers.AudioManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** Anybody in the bot's voice channel may send it away, and nobody else. */
class LeaveCommandTest {

    private final List<Guild> left = new ArrayList<>();
    private final Guild guild = mock(Guild.class);
    private final AudioManager audio = mock(AudioManager.class);
    private final GuildVoiceState voice = mock(GuildVoiceState.class);
    private final CommandContext context = mock(CommandContext.class);
    private final LeaveCommand leave = new LeaveCommand(new SimpleLanguageManager(Locale.US), left::add);

    @BeforeEach
    void setUp() {
        Member member = mock(Member.class);
        when(member.getVoiceState()).thenReturn(voice);
        when(guild.getAudioManager()).thenReturn(audio);
        when(context.getGuild()).thenReturn(Optional.of(guild));
        when(context.getMember()).thenReturn(Optional.of(member));
        when(context.getLocale()).thenReturn(Locale.US);
    }

    private static AudioChannelUnion channel(String id) {
        AudioChannelUnion channel = mock(AudioChannelUnion.class);
        when(channel.getId()).thenReturn(id);
        return channel;
    }

    private CommandResult run() {
        return leave.getCommand().execute(context);
    }

    @Test
    void somebodyInTheSameChannelSendsItAway() {
        AudioChannelUnion ours = channel("1");
        AudioChannelUnion theirs = channel("1");
        when(audio.getConnectedChannel()).thenReturn(ours);
        when(voice.getChannel()).thenReturn(theirs);

        assertTrue(run().isSuccess());

        assertEquals(List.of(guild), left);
        verify(context).replySuccess(anyString());
    }

    @Test
    void somebodyElsewhereDoesNot() {
        AudioChannelUnion ours = channel("1");
        AudioChannelUnion theirs = channel("2");
        when(audio.getConnectedChannel()).thenReturn(ours);
        when(voice.getChannel()).thenReturn(theirs);
        assertFalse(run().isSuccess());

        when(voice.getChannel()).thenReturn(null);
        assertFalse(run().isSuccess());

        assertTrue(left.isEmpty());
    }

    @Test
    void thereIsNothingToLeaveWhenItIsNowhere() {
        assertFalse(run().isSuccess());
        assertTrue(left.isEmpty());
        verify(context).replyError(anyString());
    }
}
