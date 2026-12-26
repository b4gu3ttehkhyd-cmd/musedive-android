// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.vdisplay;

interface IVirtualDisplayService {
    void destroy() = 16777114;
    int ensureDisplay(int width, int height, int densityDpi) = 1;
    int getDisplayId() = 2;
    void releaseDisplay() = 3;
    boolean launchApp(String packageName, String componentName) = 4;
    boolean tap(float x, float y, long holdMs, long secondTapGapMs) = 5;
    boolean swipe(float x1, float y1, float x2, float y2, long durationMs) = 6;
    boolean keyEvent(int keyCode) = 7;
    boolean inputText(String text) = 8;
    byte[] captureJpeg(int maxSide, int qualityPercent) = 9;
    String lastError() = 10;
    boolean isTrustedDisplay() = 11;
}
