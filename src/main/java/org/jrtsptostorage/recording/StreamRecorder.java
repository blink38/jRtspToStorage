package org.jrtsptostorage.recording;

/** Starts ffmpeg processes. Abstracted so supervision can be tested without ffmpeg. */
public interface StreamRecorder {

    RecordingHandle start(RecordingRequest request, RecorderListener listener);
}
