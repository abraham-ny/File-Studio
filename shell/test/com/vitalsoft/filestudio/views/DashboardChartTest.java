package com.vitalsoft.filestudio.views;

import com.vitalsoft.filestudio.services.FileKinds;
import com.vitalsoft.filestudio.services.StorageSummary;
import org.junit.jupiter.api.Test;

import java.util.EnumMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DashboardChartTest {
    private static StorageSummary.Result result(long videos, long images, long other) {
        var bytes = new EnumMap<FileKinds, Long>(FileKinds.class);
        bytes.put(FileKinds.VIDEOS, videos);
        bytes.put(FileKinds.IMAGES, images);
        bytes.put(FileKinds.OTHER, other);
        return new StorageSummary.Result(1, "/home/u", videos + images + other, 9, bytes);
    }

    @Test
    void slicesAreSortedWithOtherLastAndSumToOne() {
        List<Dashboard.Slice> s = Dashboard.slices(result(100, 300, 600));
        assertEquals(List.of(FileKinds.IMAGES, FileKinds.VIDEOS, FileKinds.OTHER), s.stream().map(Dashboard.Slice::kind).toList());
        assertEquals(1.0, s.stream().mapToDouble(Dashboard.Slice::share).sum(), 1e-9);
    }

    @Test
    void emptyKindsAreLeftOut() {
        assertEquals(2, Dashboard.slices(result(0, 5, 5)).size());
    }

    @Test
    void actionsNameTheBiggestKind() {
        assertEquals("Find large videos", Dashboard.chartActions(result(900, 10, 5)).get(0)[1]);
        assertEquals("Find large images", Dashboard.chartActions(result(1, 10, 5)).get(0)[1]);
        assertEquals("Find large files", Dashboard.chartActions(null).get(0)[1]);
        assertEquals(4, Dashboard.chartActions(null).size());
    }
}
