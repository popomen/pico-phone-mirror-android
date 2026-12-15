package com.picomirror.ui;

/**
 * Dedicated wide-landscape spatial Activity for landscape virtual displays (e.g. 1600x960/320)
 * and wireless camera streams on PICO Space Pro.
 *
 * Declared in AndroidManifest.xml with userLandscape orientation and PICO spatial windowcontainer
 * defaultsize="1120x680" (dp) so wide 16:10 / 16:9 streams fill the spatial window edge-to-edge
 * instead of being letterboxed inside a narrow portrait phone container.
 */
public final class LandscapeMirrorActivity extends MainActivity {
}
