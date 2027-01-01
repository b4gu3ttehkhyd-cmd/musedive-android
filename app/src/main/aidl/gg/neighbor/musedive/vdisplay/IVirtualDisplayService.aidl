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
    boolean setPackageSuspended(String packageName, boolean suspended) = 12;
    boolean isPackageSuspended(String packageName) = 13;
    boolean forceStopPackage(String packageName) = 14;
    void configureWatchdog(boolean active, String appPackage, String a11yComponent, String serviceComponent, in String[] lockedPackages) = 15;
    String[] drainWatchdogEvents() = 16;
    boolean isEmbeddedServer() = 17;
    int unsuspendAll(in String[] knownPackages) = 18;
    boolean rebindAccessibility(String a11yComponent) = 19;
    String[] suspendPackagesBatch(in String[] packages) = 20;
    String[] unsuspendPackagesBatch(in String[] packages) = 21;
    String[] listThirdPartyPackages() = 22;
    String[] listTrackedSuspendedPackages() = 23;
    String[] filterSuspendedPackages(in String[] packages) = 24;
}
