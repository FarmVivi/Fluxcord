package fr.farmvivi.fluxcord.core.command.system;

import fr.farmvivi.fluxcord.api.command.Command;
import fr.farmvivi.fluxcord.api.command.CommandContext;
import fr.farmvivi.fluxcord.api.command.CommandResult;
import fr.farmvivi.fluxcord.api.language.LanguageManager;
import fr.farmvivi.fluxcord.core.command.SimpleCommandBuilder;
import net.dv8tion.jda.api.entities.Guild;
import net.dv8tion.jda.api.entities.Member;
import net.dv8tion.jda.api.entities.channel.middleman.AudioChannel;

import java.util.function.Consumer;

/**
 * System command that sends the bot out of the voice channel.
 *
 * <p>Here and not in a plugin, because the connection is shared: one plugin plays, another listens, and none of
 * them can speak for the others. Open to anybody in the same voice channel as the bot, and to nobody else.
 */
public class LeaveCommand {

    private final Command command;
    private final LanguageManager languageManager;
    private final Consumer<Guild> leaveHandler;

    /**
     * @param languageManager the translations
     * @param leaveHandler    what actually leaves, after every plugin has put its things away
     */
    public LeaveCommand(LanguageManager languageManager, Consumer<Guild> leaveHandler) {
        this.languageManager = languageManager;
        this.leaveHandler = leaveHandler;
        command = new SimpleCommandBuilder()
                .name("leave")
                .description("Makes the bot leave the voice channel")
                .details("Stops everything the bot does there, music and listening included, then disconnects it. "
                        + "Only for people in the same voice channel.")
                .category("System")
                .guildOnly(true)
                .aliases("disconnect")
                .executor(this::execute)
                .build();
    }

    /** @return the command */
    public Command getCommand() {
        return command;
    }

    private CommandResult execute(CommandContext context, Command command) {
        Guild guild = context.getGuild().orElse(null);
        AudioChannel ours = guild == null ? null : guild.getAudioManager().getConnectedChannel();
        if (ours == null) {
            return refuse(context, "commands.leave.not_connected");
        }
        Member member = context.getMember().orElse(null);
        AudioChannel theirs = member == null || member.getVoiceState() == null
                ? null : member.getVoiceState().getChannel();
        if (theirs == null || !theirs.getId().equals(ours.getId())) {
            return refuse(context, "commands.leave.not_in_channel");
        }
        leaveHandler.accept(guild);
        context.replySuccess(languageManager.getString(context.getLocale(), "commands.leave.left"));
        return CommandResult.success();
    }

    private CommandResult refuse(CommandContext context, String key) {
        context.setEphemeral(true);
        String message = languageManager.getString(context.getLocale(), key);
        context.replyError(message);
        return CommandResult.error(message);
    }
}
