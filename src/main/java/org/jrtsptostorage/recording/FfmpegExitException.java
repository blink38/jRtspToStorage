package org.jrtsptostorage.recording;

import java.util.List;

/**
 * ffmpeg ended abnormally (non-zero exit, start failure). Carries only masked text: the message and
 * {@link #recentOutput()} never contain a password.
 */
public class FfmpegExitException extends RuntimeException {

    static final String NO_SPACE = "No space left on device";

    private final int exitCode;
    private final List<String> recentOutput;

    public FfmpegExitException(String maskedMessage, int exitCode, List<String> recentOutput) {
        super(maskedMessage);
        this.exitCode = exitCode;
        this.recentOutput = List.copyOf(recentOutput);
    }

    /** Process exit status, -1 if unknown (e.g. the process could not be started). */
    public int exitCode() {
        return exitCode;
    }

    /** Last stderr lines of ffmpeg (masked), oldest first. */
    public List<String> recentOutput() {
        return recentOutput;
    }

    /** True if ffmpeg reported ENOSPC ("No space left on device"). */
    public boolean isNoSpaceLeft() {
        return isNoSpaceLeft(getMessage()) || recentOutput.stream().anyMatch(FfmpegExitException::isNoSpaceLeft);
    }

    static boolean isNoSpaceLeft(String text) {
        return text != null && text.contains(NO_SPACE);
    }
}
