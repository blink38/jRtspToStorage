package org.jrtsptostorage.event;

import java.time.Instant;
import org.jrtsptostorage.recording.CameraState;

/** Published by CameraSupervisor on each state transition. {@code lastError} is already masked. */
public record CameraStateChangedEvent(String camera, CameraState state, String lastError, Instant at) {
}
