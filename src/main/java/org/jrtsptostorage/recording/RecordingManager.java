package org.jrtsptostorage.recording;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.jrtsptostorage.config.AlertingProperties;
import org.jrtsptostorage.config.CameraProperties;
import org.jrtsptostorage.config.LifecyclePhases;
import org.jrtsptostorage.config.RecordingProperties;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Starts one {@link CameraSupervisor} per configured camera, each on a virtual thread. Started last and stopped
 * first ({@link LifecyclePhases#RECORDING}): stop() graceStops every ffmpeg (current segment finalised), kills
 * those still running after 10 s and waits for the supervisors to end.
 */
@Log4j2
@Component
@RequiredArgsConstructor
public class RecordingManager implements SmartLifecycle, RecordingStatus {

    static final Duration POLL_INTERVAL = Duration.ofSeconds(1);
    /** Supervisor grace (10 s) + kill wait (5 s) + margin. */
    static final Duration JOIN_TIMEOUT = Duration.ofSeconds(20);

    private final CameraProperties cameras;
    private final RecordingProperties recording;
    private final AlertingProperties alerting;
    private final StreamRecorder recorder;
    private final OutputDirectoryProvider outputs;
    private final ApplicationEventPublisher events;
    private final Clock clock;

    private final Map<String, CameraSupervisor> supervisors = new ConcurrentHashMap<>();
    private final Map<String, Thread> threads = new LinkedHashMap<>();
    private volatile boolean running;

    @Override
    public synchronized void start() {
        if (running) {
            return;
        }
        cameras.flux().forEach((name, config) -> {
            CameraSupervisor supervisor = new CameraSupervisor(name, config.flux(), recording,
                    alerting.cameraOfflineAfter(), recorder, outputs, events, clock, POLL_INTERVAL);
            supervisors.put(name, supervisor);
            threads.put(name, Thread.ofPlatform().name("camera-" + name).start(supervisor));
            log.info("Camera {}: recording started", name);
        });
        running = true;
    }

    @Override
    public synchronized void stop() {
        if (!running) {
            return;
        }
        log.info("Stopping recording of {} camera(s)", supervisors.size());
        supervisors.values().forEach(CameraSupervisor::requestStop);
        long deadline = System.nanoTime() + JOIN_TIMEOUT.toNanos();
        for (Map.Entry<String, Thread> e : threads.entrySet()) {
            long remainingMs = Math.max(1, (deadline - System.nanoTime()) / 1_000_000);
            try {
                if (!e.getValue().join(Duration.ofMillis(remainingMs))) {
                    log.error("Camera {}: supervisor did not stop in time", e.getKey());
                }
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        threads.clear();
        supervisors.clear();
        running = false;
        log.info("Recording stopped");
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return LifecyclePhases.RECORDING;
    }

    /** Unknown or not (yet) supervised cameras are reported OFFLINE. */
    @Override
    public CameraState state(String camera) {
        CameraSupervisor s = supervisors.get(camera);
        return s == null ? CameraState.OFFLINE : s.state();
    }

    @Override
    public boolean isRecording(String camera) {
        CameraSupervisor s = supervisors.get(camera);
        return s != null && s.isRecording();
    }

    @Override
    public Optional<Path> activeSegment(String camera) {
        CameraSupervisor s = supervisors.get(camera);
        return s == null ? Optional.empty() : s.activeSegment();
    }
}
