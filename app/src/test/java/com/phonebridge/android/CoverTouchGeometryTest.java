package com.phonebridge.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class CoverTouchGeometryTest {
    private static final float DELTA = 0.01f;

    @Test public void mapsPortraitSourceIntoCenteredSquareCover() {
        float[] point = CoverTouchGeometry.mapToSource(360f, 360f, 720, 720, 1080, 2400);
        assertEquals(540f, point[0], DELTA);
        assertEquals(1200f, point[1], DELTA);
    }

    @Test public void rejectsTapsInLetterboxedSideBars() {
        assertNull(CoverTouchGeometry.mapToSource(197f, 360f, 720, 720, 1080, 2400));
        assertNull(CoverTouchGeometry.mapToSource(522f, 360f, 720, 720, 1080, 2400));
    }

    @Test public void clampsSwipeEndpointToNearestImageEdge() {
        float[] point = CoverTouchGeometry.clampToSource(900f, 360f, 720, 720, 1080, 2400);
        assertEquals(1078.33f, point[0], 0.1f);
        assertEquals(1200f, point[1], DELTA);
    }

    @Test public void rejectsInvalidDimensionsAndNonFiniteCoordinates() {
        assertNull(CoverTouchGeometry.mapToSource(Float.NaN, 10f, 720, 720, 1080, 2400));
        assertNull(CoverTouchGeometry.mapToSource(10f, 10f, 0, 720, 1080, 2400));
        assertNull(CoverTouchGeometry.clampToSource(10f, 10f, 720, 720, 0, 2400));
    }
}
