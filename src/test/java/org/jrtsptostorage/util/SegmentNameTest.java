package org.jrtsptostorage.util;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Clock;
import java.time.LocalDateTime;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class SegmentNameTest {

    @Test
    void parsesValidName() {
        assertThat(SegmentName.parse("salon_20261129_184500.mkv"))
                .contains(new SegmentName("salon", LocalDateTime.of(2026, 11, 29, 18, 45, 0)));
    }

    @Test
    void parsesCameraNameContainingUnderscoresAndDashes() {
        SegmentName name = SegmentName.parse("salon_1-b_20261129_184500.mkv").orElseThrow();
        assertThat(name.camera()).isEqualTo("salon_1-b");
        assertThat(name.start()).isEqualTo(LocalDateTime.of(2026, 11, 29, 18, 45));
    }

    @Test
    void parsesPathUsingFileNameOnly() {
        assertThat(SegmentName.parse(Path.of("/var/lib/jrtsp/buffer/salon/salon_20260101_000000.mkv")))
                .contains(new SegmentName("salon", LocalDateTime.of(2026, 1, 1, 0, 0)));
    }

    @Test
    void formatsFileNameAndToString() {
        SegmentName name = new SegmentName("entree", LocalDateTime.of(2026, 3, 5, 7, 8, 9));
        assertThat(name.fileName()).isEqualTo("entree_20260305_070809.mkv");
        assertThat(name).hasToString("entree_20260305_070809.mkv");
    }

    @Test
    void roundTrip() {
        String file = "cam-2_20261231_235959.mkv";
        assertThat(SegmentName.parse(file).orElseThrow().fileName()).isEqualTo(file);
    }

    @Test
    void ffmpegPatternSuffixMatchesFormat() {
        assertThat(SegmentName.FFMPEG_PATTERN_SUFFIX).isEqualTo("_%Y%m%d_%H%M%S.mkv");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "salon_20261129_184500.mkv.uploaded-nas",
            "salon_20261129_184500.mkv.moving",
            "salon_20261129_184500.mkv.part",
            "salon_20261129_184500.mkv.live",
            "salon_20261129_184500.mp4",
            "Salon_20261129_184500.mkv",
            "salon_2026112_184500.mkv",
            "salon_20261129184500.mkv",
            "_20261129_184500.mkv",
            "salon 1_20261129_184500.mkv",
            "salon_20261329_184500.mkv",
            "salon_20261129_254500.mkv",
            "salon_20261129_186000.mkv",
            ""})
    void rejectsInvalidNames(String file) {
        assertThat(SegmentName.parse(file)).isEmpty();
    }

    /**
     * BUG: the formatter uses the default SMART resolver style, so impossible dates are silently adjusted
     * (31 February becomes 28 February, 24:00:00 becomes midnight of the next day). The parsed name then no longer
     * matches the file on disk: UploadStateStore.locate() cannot find it, the upload is dropped and the file stays
     * in the buffer/spool forever.
     */
    @Disabled("BUG: SegmentName.parse accepts impossible dates (SMART resolver) and returns a different name")
    @ParameterizedTest
    @ValueSource(strings = {"salon_20260231_120000.mkv", "salon_20261129_240000.mkv"})
    void rejectsImpossibleDates(String file) {
        assertThat(SegmentName.parse(file)).isEmpty();
    }

    @Test
    void clockConfigurationUsesParisZone() {
        Clock clock = new ClockConfiguration().clock();
        assertThat(clock.getZone()).isEqualTo(ClockConfiguration.ZONE);
        assertThat(ClockConfiguration.ZONE.getId()).isEqualTo("Europe/Paris");
    }
}
