package org.jrtsptostorage.recording;

import com.github.kokorin.jaffree.process.Stopper;
import java.io.IOException;
import java.io.OutputStream;
import java.util.OptionalInt;
import lombok.extern.log4j.Log4j2;

/**
 * Replaces Jaffree's FFmpegStopper: its graceStop closes stdin after {@code q} and its forceStop only sends
 * {@code qq} on that closed stdin, so it cannot kill a hung ffmpeg. Here graceStop writes {@code q} (stdin kept
 * open) and forceStop kills the process. Requests made before the process exists are applied once it is set.
 */
@Log4j2
final class ProcessStopper implements Stopper {

    private volatile Process process;
    private volatile boolean graceRequested;
    private volatile boolean forceRequested;

    @Override
    public synchronized void setProcess(Process process) {
        this.process = process;
        if (forceRequested) {
            process.destroyForcibly();
        } else if (graceRequested) {
            sendQuit(process);
        }
    }

    @Override
    public synchronized void graceStop() {
        graceRequested = true;
        Process p = process;
        if (p != null) {
            sendQuit(p);
        }
    }

    @Override
    public synchronized void forceStop() {
        forceRequested = true;
        Process p = process;
        if (p != null) {
            p.destroyForcibly();
        }
    }

    OptionalInt exitCode() {
        Process p = process;
        if (p == null || p.isAlive()) {
            return OptionalInt.empty();
        }
        return OptionalInt.of(p.exitValue());
    }

    private static void sendQuit(Process p) {
        try {
            OutputStream stdin = p.getOutputStream();
            stdin.write('q');
            stdin.flush();
        } catch (IOException e) {
            log.debug("Could not send q to ffmpeg: {}", e.getMessage());
        }
    }
}
