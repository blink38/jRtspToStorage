package org.jrtsptostorage.recording;

import com.github.kokorin.jaffree.JaffreeException;
import com.github.kokorin.jaffree.ffmpeg.FFmpegResult;
import com.github.kokorin.jaffree.process.ProcessHandler;
import com.github.kokorin.jaffree.process.ProcessHelper;
import com.github.kokorin.jaffree.process.Stopper;
import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Jaffree's {@link ProcessHandler#execute()} logs the full command line at INFO ("Command constructed: ..."),
 * which contains the camera password. This subclass starts the process itself without logging the command, then
 * delegates to the unchanged {@link ProcessHandler#interactWithProcess} (stream readers, helpers, exit status).
 */
final class QuietProcessHandler extends ProcessHandler<FFmpegResult> {

    private final Path executable;
    private List<String> arguments = List.of();
    private List<ProcessHelper> helpers = List.of();
    private Stopper stopper;

    QuietProcessHandler(Path executable) {
        super(executable, null);
        this.executable = executable;
    }

    @Override
    public synchronized ProcessHandler<FFmpegResult> setArguments(List<String> arguments) {
        this.arguments = List.copyOf(arguments);
        return super.setArguments(arguments);
    }

    @Override
    public synchronized ProcessHandler<FFmpegResult> setHelpers(List<ProcessHelper> helpers) {
        this.helpers = helpers == null ? List.of() : List.copyOf(helpers);
        return super.setHelpers(helpers);
    }

    @Override
    public synchronized ProcessHandler<FFmpegResult> setStopper(Stopper stopper) {
        this.stopper = stopper;
        return super.setStopper(stopper);
    }

    @Override
    public synchronized FFmpegResult execute() {
        List<String> command = new ArrayList<>(arguments.size() + 1);
        command.add(executable.toString());
        command.addAll(arguments);
        Process process = null;
        try {
            try {
                process = new ProcessBuilder(command).start();
            } catch (IOException e) {
                // the message names the executable only ("Cannot run program ...: error=2, ...")
                throw new JaffreeException("Failed to start " + executable + ": " + e.getMessage());
            }
            if (stopper != null) {
                stopper.setProcess(process);
            }
            return interactWithProcess(process);
        } finally {
            if (process != null) {
                process.destroy();
                closeQuietly(process.getInputStream());
                closeQuietly(process.getOutputStream());
                closeQuietly(process.getErrorStream());
            }
            helpers.forEach(QuietProcessHandler::closeQuietly);
        }
    }

    private static void closeQuietly(Closeable c) {
        try {
            if (c != null) {
                c.close();
            }
        } catch (IOException | RuntimeException ignored) {
            // best effort
        }
    }
}
