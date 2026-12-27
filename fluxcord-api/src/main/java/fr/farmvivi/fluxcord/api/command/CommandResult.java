package fr.farmvivi.fluxcord.api.command;

/**
 * Represents the result of a command execution.
 * Contains information about success/failure and possible error messages.
 */
public class CommandResult {

    private final boolean success;
    private final String errorMessage;
    private final String missingPermission;

    private CommandResult(boolean success, String errorMessage) {
        this(success, errorMessage, null);
    }

    private CommandResult(boolean success, String errorMessage, String missingPermission) {
        this.success = success;
        this.errorMessage = errorMessage;
        this.missingPermission = missingPermission;
    }

    /**
     * Creates a successful result without any specific message.
     *
     * @return a successful result
     */
    public static CommandResult success() {
        return new CommandResult(true, null);
    }

    /**
     * Creates a successful result with a specific success message.
     *
     * @param message the success message
     * @return a successful result
     */
    public static CommandResult success(String message) {
        return new CommandResult(true, message);
    }

    /**
     * Creates a failed result with an error message.
     *
     * @param errorMessage the error message
     * @return a failed result
     */
    public static CommandResult error(String errorMessage) {
        return new CommandResult(false, errorMessage);
    }

    /**
     * Creates the result of a command that did not run because the person who asked lacks a permission.
     *
     * @param permission   the permission they would need
     * @param errorMessage what to tell them
     * @return a failed result
     */
    public static CommandResult missingPermission(String permission, String errorMessage) {
        return new CommandResult(false, errorMessage, permission);
    }

    /**
     * Gets the permission the person who asked would need, for a caller that has to explain the refusal in its
     * own words.
     *
     * @return the permission, or null when the command was not refused for that reason
     */
    public String getMissingPermission() {
        return missingPermission;
    }

    /**
     * Checks if the command execution was successful.
     *
     * @return true if the command execution was successful
     */
    public boolean isSuccess() {
        return success;
    }

    /**
     * Gets the error message if the command execution failed.
     *
     * @return the error message, or null if the command execution was successful
     */
    public String getErrorMessage() {
        return errorMessage;
    }
}
