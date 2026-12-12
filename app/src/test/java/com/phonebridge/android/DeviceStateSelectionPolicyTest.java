package com.phonebridge.android;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class DeviceStateSelectionPolicyTest {
    private static final String STATES =
            "exit=0\n" +
            "identifier=1, name='CLOSED'\n" +
            "identifier=2, name='HALF_OPENED'\n" +
            "identifier=3, name='OPENED'\n" +
            "identifier=4, name='CONCURRENT_OUTER_DEFAULT'\n" +
            "identifier=5, name='CONCURRENT_INNER_DEFAULT'\n";

    @Test public void prefersExactConcurrentInnerState() {
        assertEquals("5", DeviceStateSelectionPolicy.findTargetStateId(STATES, "dual"));
    }

    @Test public void acceptsConcurrentInnerFallbackWhenExactNameIsMissing() {
        assertEquals("8", DeviceStateSelectionPolicy.findTargetStateId(
                "exit=0\nidentifier=8, name='CONCURRENT_INNER_SECONDARY'\n", "dual"));
    }

    @Test public void selectsClosedOrFoldedStateForCoverMode() {
        assertEquals("1", DeviceStateSelectionPolicy.findTargetStateId(STATES, "cover"));
        assertEquals("9", DeviceStateSelectionPolicy.findTargetStateId(
                "exit=0\nidentifier=9, name='FOLDED'\n", "cover"));
    }

    @Test public void selectsOpenedStateForInnerModeButNeverHalfOpened() {
        assertEquals("3", DeviceStateSelectionPolicy.findTargetStateId(STATES, "inner"));
        assertNull(DeviceStateSelectionPolicy.findTargetStateId(
                "exit=0\nidentifier=2, name='HALF_OPENED'\n", "inner"));
    }

    @Test public void unknownModesAndMissingStatesAreRejected() {
        assertNull(DeviceStateSelectionPolicy.findTargetStateId(STATES, "unknown"));
        assertNull(DeviceStateSelectionPolicy.findTargetStateId("exit=0\n", "cover"));
    }
}
