package org.jrtsptostorage.recording;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.jrtsptostorage.config.LifecyclePhases;
import org.jrtsptostorage.recording.CameraSupervisorTest.FakeOutputs;
import org.jrtsptostorage.testsupport.MutableClock;
import org.jrtsptostorage.testsupport.TestProps;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RecordingManagerTest {

    @TempDir
    Path tmp;

    private MutableClock clock;
    private FakeRecorder recorder;
    private RecordingManager manager;

    @BeforeEach
    void setUp() {
        clock = MutableClock.at("2026-11-29T18:45:00");
        recorder = new FakeRecorder(clock);
        OutputDirectoryProvider outputs = new OutputDirectoryProvider() {
            @Override
            public Path outputDirectory(String camera) {
                return tmp.resolve(camera);
            }

            @Override
            public void reportNoSpace(String camera) {
            }
        };
        manager = new RecordingManager(
                TestProps.cameras(Map.of("salon", List.of("nas"), "entree", List.of("nas"))),
                TestProps.recording(), TestProps.alerting(), recorder, outputs, event -> { }, clock);
    }

    @AfterEach
    void tearDown() {
        manager.stop();
    }

    @Test
    void startsOneSupervisorPerCameraAndStopsThemGracefully() throws IOException {
        assertThat(manager.isRunning()).isFalse();
        assertThat(manager.state("salon")).isEqualTo(CameraState.OFFLINE);
        assertThat(manager.isRecording("salon")).isFalse();
        assertThat(manager.activeSegment("salon")).isEmpty();

        manager.start();
        manager.start(); // idempotent
        assertThat(manager.isRunning()).isTrue();
        await().atMost(Duration.ofSeconds(5)).until(() -> recorder.starts() == 2);
        assertThat(recorder.requests).extracting(RecordingRequest::camera).containsExactlyInAnyOrder("salon", "entree");
        await().atMost(Duration.ofSeconds(5))
                .until(() -> manager.isRecording("salon") && manager.isRecording("entree"));
        assertThat(manager.state("salon")).isEqualTo(CameraState.RECONNECTING);

        Path segment = Files.write(Files.createDirectories(tmp.resolve("salon")).resolve("salon_20261129_184500.mkv"),
                new byte[10]);
        assertThat(manager.activeSegment("salon")).contains(segment);
        assertThat(manager.activeSegment("entree")).isEmpty();
        assertThat(manager.state("unknown")).isEqualTo(CameraState.OFFLINE);
        assertThat(manager.isRecording("unknown")).isFalse();
        assertThat(manager.activeSegment("unknown")).isEmpty();

        long before = System.nanoTime();
        manager.stop();
        assertThat(Duration.ofNanos(System.nanoTime() - before)).isLessThan(Duration.ofSeconds(5));
        assertThat(manager.isRunning()).isFalse();
        assertThat(recorder.handles).allSatisfy(h -> {
            assertThat(h.graceStops.get()).isPositive();
            assertThat(h.forceStops).hasValue(0);
        });
        assertThat(manager.isRecording("salon")).isFalse();
        assertThat(manager.state("salon")).isEqualTo(CameraState.OFFLINE);
        manager.stop(); // idempotent
    }

    @Test
    void phaseIsRecording() {
        assertThat(manager.getPhase()).isEqualTo(LifecyclePhases.RECORDING);
        assertThat(new FakeOutputs(tmp).outputDirectory("x")).isEqualTo(tmp);
    }
}
