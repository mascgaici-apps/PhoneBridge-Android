package com.phonebridge.android;

/**
 * Dedicated external-display host for the system mirror.
 *
 * Keeping this component separate from the launcher Activity prevents singleTask
 * reuse from moving the launcher itself onto the cover display before it can
 * report the launch result and close.
 */
public final class CoverMirrorHostActivity extends CoverMirrorActivity {
}
