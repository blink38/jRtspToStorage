package org.jrtsptostorage.recording;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntFunction;

/** Test double of {@link StreamRecorder}: no process, handles completed by the test. */
final class FakeRecorder implements StreamRecorder {

    final List<RecordingRequest> requests = new CopyOnWriteArrayList<>();
    final List<Instant> startTimes = new CopyOnWriteArrayList<>();
    final List<FakeHandle> handles = new CopyOnWriteArrayList<>();
    private final Clock clock;
    /** Builds the handle of the n-th start (0-based). */
    volatile IntFunction<FakeHandle> behaviour = n -> FakeHandle.running();
    volatile RecorderListener listener;

    FakeRecorder(Clock clock) {
        this.clock = clock;
    }

    @Override
    public RecordingHandle start(RecordingRequest request, RecorderListener listener) {
        int n = requests.size();
        requests.add(request);
        startTimes.add(clock.instant());
        this.listener = listener;
        FakeHandle handle = behaviour.apply(n);
        handles.add(handle);
        return handle;
    }

    int starts() {
        return requests.size();
    }

    FakeHandle current() {
        return handles.isEmpty() ? null : handles.get(handles.size() - 1);
    }

    static final class FakeHandle implements RecordingHandle {

        final CompletableFuture<Void> completion = new CompletableFuture<>();
        final AtomicInteger graceStops = new AtomicInteger();
        final AtomicInteger forceStops = new AtomicInteger();

        static FakeHandle running() {
            return new FakeHandle();
        }

        static FakeHandle failed(String message) {
            FakeHandle h = new FakeHandle();
            h.completion.completeExceptionally(new FfmpegExitException(message, 1, List.of()));
            return h;
        }

        static FakeHandle exitedNormally() {
            FakeHandle h = new FakeHandle();
            h.completion.complete(null);
            return h;
        }

        /** ffmpeg finalises the segment and exits 0 on {@code q}. */
        @Override
        public void graceStop() {
            graceStops.incrementAndGet();
            completion.complete(null);
        }

        @Override
        public void forceStop() {
            forceStops.incrementAndGet();
            completion.completeExceptionally(new FfmpegExitException("killed", 137, List.of()));
        }

        @Override
        public CompletableFuture<Void> completion() {
            return completion;
        }
    }
}
