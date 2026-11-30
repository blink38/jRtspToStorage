# jRtspToStorage — conventions

`SPECIFICATIONS.md` is the source of truth. Do not change a validated decision; ask the owner when in doubt.
`docs/camera-c6n-ffprobe.md` holds the real camera measurements (HEVC 2880x1620 15 fps, optional AAC 16 kHz mono,
~1 Mbit/s, keyframe every 4 s).

## Build
- JDK 21, Maven: `mvn verify` (unit `*Test` via Surefire, integration `*IT` via Failsafe + Testcontainers).
- Spring Boot 4.2.0, no web server, virtual threads.

## Code style
- Code and comments in English; user documentation (README, deploy docs) in French.
- Configuration = immutable records in `config/` (`@ConfigurationProperties`, `@DefaultValue`). Do not use Lombok there.
- Components use Lombok: `@RequiredArgsConstructor` for constructor injection, `@Log4j2` for logging,
  `@Data`/`@Value`/`@Builder` where useful. Prefer records for plain data.
- Every time-dependent piece of logic takes the injected `java.time.Clock` (Europe/Paris, `util/ClockConfiguration`).
- Never log or e-mail a password, passphrase, secret key or unmasked RTSP URL. Mask with `RtspUrls`.

## Shared contracts (written in phase 0 — change only with the coordinator's agreement)
- `util/SegmentName`: `<camera>_yyyyMMdd_HHmmss.mkv` parsing/formatting.
- `storage/RemotePathResolver`: `<camera>/yyyy/MM/dd/<file>` remote keys and date extraction.
- `spool/UploadStateStore`: marker files `<file>.uploaded-<storage>`, `locate`, `markUploaded`, `moveToSpool`,
  `delete`. A segment is identified by its `SegmentName`; it lives in `<buffer>/<camera>/` or `<spool>/<camera>/`.
- `spool/Segment`, `spool/CompletedSegmentSink` (scanner → upload, idempotent).
- `recording/StreamRecorder`, `RecordingHandle`, `RecorderListener`, `RecordingRequest`, `RecordingStatus`, `CameraState`.
- `storage/VideoStorage`, `LiveCapableStorage`, `VideoStorageFactory`, `StorageRegistry`, `StorageException`, `RemoteFile`.
- `event/*`: Spring application events; producers publish via `ApplicationEventPublisher`, `alerting` consumes.
- `config/LifecyclePhases`: recording stops before uploads drain.

## Threads (JDK 21)
- Virtual threads pin their carrier inside `synchronized` waits and `Process.waitFor()` (Jaffree's
  `ProcessHandler.execute()` is `synchronized`). On a 4-core Pi 3, 2 cameras would pin every carrier.
- Long-blocking work therefore runs on platform threads: camera supervisors, ffmpeg runners, remux readers,
  upload workers, mail sender, startup live recovery. Virtual threads only for short tasks (scanner, buffer manager,
  retention startup, SFTP probe).
