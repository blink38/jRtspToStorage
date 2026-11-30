package org.jrtsptostorage.storage;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.LocalDate;
import java.time.LocalDateTime;
import org.jrtsptostorage.util.SegmentName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class RemotePathResolverTest {

    @Test
    void remoteKeyFromSegmentName() {
        SegmentName name = new SegmentName("salon", LocalDateTime.of(2026, 11, 29, 18, 45));
        assertThat(RemotePathResolver.remoteKey(name)).isEqualTo("salon/2026/11/29/salon_20261129_184500.mkv");
    }

    @Test
    void remoteKeyPadsMonthAndDay() {
        SegmentName name = new SegmentName("entree", LocalDateTime.of(2027, 1, 5, 0, 0, 1));
        assertThat(RemotePathResolver.remoteKey(name)).isEqualTo("entree/2027/01/05/entree_20270105_000001.mkv");
    }

    @Test
    void remoteKeyFromFileName() {
        assertThat(RemotePathResolver.remoteKey("salon_20261129_184500.mkv"))
                .contains("salon/2026/11/29/salon_20261129_184500.mkv");
    }

    @ParameterizedTest
    @ValueSource(strings = {"salon_20261129_184500.mkv.live", "salon.mkv", "SALON_20261129_184500.mkv",
            "salon_20261129_184500.mkv.uploaded-nas", "../salon_20261129_184500.mkv", ""})
    void remoteKeyRejectsInvalidFileNames(String file) {
        assertThat(RemotePathResolver.remoteKey(file)).isEmpty();
    }

    @Test
    void dateOfFileKeyAndDirectory() {
        assertThat(RemotePathResolver.dateOf("salon/2026/11/29/salon_20261129_184500.mkv"))
                .contains(LocalDate.of(2026, 11, 29));
        assertThat(RemotePathResolver.dateOf("salon/2026/11/29")).contains(LocalDate.of(2026, 11, 29));
        assertThat(RemotePathResolver.dateOf("salon/2028/02/29/x.live")).contains(LocalDate.of(2028, 2, 29));
    }

    @Test
    void dateOfRoundTripsWithRemoteKey() {
        SegmentName name = new SegmentName("cam_1", LocalDateTime.of(2026, 12, 31, 23, 59, 59));
        assertThat(RemotePathResolver.dateOf(RemotePathResolver.remoteKey(name)))
                .contains(LocalDate.of(2026, 12, 31));
    }

    @ParameterizedTest
    @ValueSource(strings = {"salon/2026/11", "salon/2026/13/01", "salon/2026/02/30", "salon/2026/11/32",
            "salon/26/11/29", "Salon/2026/11/29", "/salon/2026/11/29", "salon/2026/11/29x", "salon", ""})
    void dateOfRejectsInvalidKeys(String key) {
        assertThat(RemotePathResolver.dateOf(key)).isEmpty();
    }
}
