package org.jrtsptostorage.recording;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import org.junit.jupiter.api.Test;

class ProcessStopperTest {

    private final ByteArrayOutputStream stdin = new ByteArrayOutputStream();
    private final Process process = mock(Process.class);

    ProcessStopperTest() {
        when(process.getOutputStream()).thenReturn(stdin);
    }

    @Test
    void graceStopWritesQuitWithoutClosingStdin() {
        ProcessStopper stopper = new ProcessStopper();
        stopper.setProcess(process);
        stopper.graceStop();
        assertThat(stdin.toString()).isEqualTo("q");
        verify(process, never()).destroyForcibly();
    }

    @Test
    void forceStopKillsTheProcess() {
        ProcessStopper stopper = new ProcessStopper();
        stopper.setProcess(process);
        stopper.forceStop();
        verify(process).destroyForcibly();
    }

    @Test
    void requestsBeforeTheProcessExistsAreAppliedOnSet() {
        ProcessStopper grace = new ProcessStopper();
        grace.graceStop();
        grace.setProcess(process);
        assertThat(stdin.toString()).isEqualTo("q");

        Process other = mock(Process.class);
        ProcessStopper force = new ProcessStopper();
        force.graceStop();
        force.forceStop();
        force.setProcess(other);
        verify(other).destroyForcibly();
    }

    @Test
    void graceStopIgnoresBrokenStdin() {
        Process broken = mock(Process.class);
        when(broken.getOutputStream()).thenReturn(new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                throw new IOException("Broken pipe");
            }
        });
        ProcessStopper stopper = new ProcessStopper();
        stopper.setProcess(broken);
        stopper.graceStop();
        verify(broken, never()).destroyForcibly();
    }

    @Test
    void exitCodeOnlyOnceTheProcessEnded() {
        ProcessStopper stopper = new ProcessStopper();
        assertThat(stopper.exitCode()).isEmpty();
        stopper.setProcess(process);
        when(process.isAlive()).thenReturn(true);
        assertThat(stopper.exitCode()).isEmpty();
        when(process.isAlive()).thenReturn(false);
        when(process.exitValue()).thenReturn(255);
        assertThat(stopper.exitCode()).hasValue(255);
    }
}
