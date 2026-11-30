package org.jrtsptostorage.spool;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import org.jrtsptostorage.spool.SegmentFiles.LocalSegment;
import org.jrtsptostorage.util.SegmentName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SegmentFilesTest {

    @TempDir
    Path tmp;

    private static LocalSegment seg(String fileName) {
        SegmentName name = SegmentName.parse(fileName).orElseThrow();
        return new LocalSegment(name, Path.of(fileName), 1, Instant.EPOCH);
    }

    @Test
    void listsOnlySegmentFilesOfTheCameraOldestFirst() throws IOException {
        Path dir = Files.createDirectories(tmp.resolve("salon"));
        Files.write(dir.resolve("salon_20261129_184600.mkv"), new byte[20]);
        Files.write(dir.resolve("salon_20261129_184500.mkv"), new byte[10]);
        Files.createFile(dir.resolve("salon_20261129_184500.mkv.uploaded-nas"));
        Files.createFile(dir.resolve("salon_20261129_184700.mkv.moving"));
        Files.createFile(dir.resolve("salon_20261129_184700.mkv.part"));
        Files.createFile(dir.resolve("salon_1_20261129_184500.mkv"));
        Files.createFile(dir.resolve("entree_20261129_184500.mkv"));
        Files.createFile(dir.resolve("salon_garbage.mkv"));
        Files.createDirectory(dir.resolve("salon_20261129_184800.mkv"));
        Instant mtime = Instant.parse("2026-11-29T17:46:00Z");
        Files.setLastModifiedTime(dir.resolve("salon_20261129_184600.mkv"), FileTime.from(mtime));

        List<LocalSegment> list = SegmentFiles.list(dir, "salon");
        assertThat(list).extracting(s -> s.name().fileName())
                .containsExactly("salon_20261129_184500.mkv", "salon_20261129_184600.mkv");
        assertThat(list.get(0).size()).isEqualTo(10);
        assertThat(list.get(1).lastModified()).isEqualTo(mtime);
        assertThat(list.get(1).path()).isEqualTo(dir.resolve("salon_20261129_184600.mkv"));
        assertThat(SegmentFiles.list(dir, "salon_1")).hasSize(1);
    }

    @Test
    void missingDirectoryIsEmpty() {
        assertThat(SegmentFiles.list(tmp.resolve("nope"), "salon")).isEmpty();
    }

    @Test
    void listOfSeveralDirectoriesDeduplicatesByNameFirstWins() throws IOException {
        Path buffer = Files.createDirectories(tmp.resolve("buffer"));
        Path spool = Files.createDirectories(tmp.resolve("spool"));
        Files.write(buffer.resolve("salon_20261129_184600.mkv"), new byte[2]);
        Files.write(spool.resolve("salon_20261129_184600.mkv"), new byte[3]);
        Files.write(spool.resolve("salon_20261129_184500.mkv"), new byte[4]);
        List<LocalSegment> list = SegmentFiles.list(List.of(buffer, spool), "salon");
        assertThat(list).extracting(LocalSegment::path).containsExactly(
                spool.resolve("salon_20261129_184500.mkv"), buffer.resolve("salon_20261129_184600.mkv"));
    }

    @Test
    void newest() {
        assertThat(SegmentFiles.newest(List.of())).isEmpty();
        LocalSegment a = seg("salon_20261129_184500.mkv");
        LocalSegment b = seg("salon_20261129_184600.mkv");
        assertThat(SegmentFiles.newest(List.of(a, b))).contains(b);
    }

    @Test
    void finishedWhenANewerSegmentExistsOrNoFfmpegRuns() {
        LocalSegment a = seg("salon_20261129_184500.mkv");
        LocalSegment b = seg("salon_20261129_184600.mkv");
        List<LocalSegment> all = List.of(a, b);
        assertThat(SegmentFiles.isFinished(a, all, true)).isTrue();
        assertThat(SegmentFiles.isFinished(b, all, true)).isFalse();
        assertThat(SegmentFiles.isFinished(b, all, false)).isTrue();
        assertThat(SegmentFiles.isFinished(a, List.of(), true)).isTrue();
    }

    @Test
    void totalSizeCountsEveryRegularFileRecursively() throws IOException {
        assertThat(SegmentFiles.totalSize(tmp.resolve("missing"))).isZero();
        Path a = Files.createDirectories(tmp.resolve("root/a"));
        Path b = Files.createDirectories(tmp.resolve("root/b/c"));
        Files.write(a.resolve("x.mkv"), new byte[100]);
        Files.write(a.resolve("x.mkv.uploaded-nas"), new byte[0]);
        Files.write(b.resolve("y"), new byte[23]);
        assertThat(SegmentFiles.totalSize(tmp.resolve("root"))).isEqualTo(123);
    }

    @Test
    void segmentRecordExposesCamera() {
        SegmentName name = new SegmentName("salon", LocalDateTime.of(2026, 1, 1, 0, 0));
        assertThat(new Segment(name, Path.of("x")).camera()).isEqualTo("salon");
    }
}
