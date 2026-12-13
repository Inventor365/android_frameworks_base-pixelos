/*
 * Copyright (C) 2026 Lunaris AOSP
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.internal.util.custom;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Process;
import android.os.SystemProperties;
import android.util.Log;

import dalvik.system.PathClassLoader;

import java.io.File;
import java.lang.reflect.Method;

/**
 * Smart ROM-level bootstrap for built-in PixelLauncherEnhanced mods without LSPosed.
 *
 * <p>Activates strictly in {@code com.google.android.apps.nexuslauncher}'s main process and
 * only when Pixel Launcher is selected in QuickSwitch ({@code persist.sys.default_launcher == 1}).
 * All other processes exit immediately without loading any hook runtime classes.
 *
 * @hide
 */
public final class PixelLauncherHookBootstrap {
    private static final String TAG = "PixelLauncherHook";
    private static final String PIXEL_LAUNCHER_PACKAGE = "com.google.android.apps.nexuslauncher";
    private static final String PLE_PACKAGE = "com.drdisagree.pixellauncherenhanced";
    private static final String RUNTIME_JAR = "/system_ext/framework/ple-hook-runtime.jar";
    private static final String ENTRY_CLASS = "com.lunaris.ple.runtime.PixelLauncherHookEntry";
    private static final String QUICKSWITCH_PROP = "persist.sys.default_launcher";
    private static final int QUICKSWITCH_PIXEL_LAUNCHER = 1;

    private static volatile boolean sAttempted = false;

    private PixelLauncherHookBootstrap() {}

    public static void maybeInit(
            Context appContext,
            ApplicationInfo targetAppInfo,
            String processName,
            ClassLoader targetClassLoader) {
        if (targetAppInfo == null || processName == null) {
            return;
        }
        // Zero-cost fast path for all non-Pixel-Launcher processes and child processes.
        if (!PIXEL_LAUNCHER_PACKAGE.equals(targetAppInfo.packageName)
                || !PIXEL_LAUNCHER_PACKAGE.equals(processName)) {
            return;
        }
        if (Process.isIsolated() || sAttempted) {
            return;
        }
        // Smart detection: default to Pixel Launcher on ROMs without QuickSwitch,
        // while still honoring an explicit non-1 override if configured.
        if (SystemProperties.getInt(QUICKSWITCH_PROP, QUICKSWITCH_PIXEL_LAUNCHER)
                != QUICKSWITCH_PIXEL_LAUNCHER) {
            Log.i(TAG, "Skipping PixelLauncherEnhanced hooks: Pixel Launcher is not selected");
            return;
        }
        sAttempted = true;

        try {
            File runtimeJar = new File(RUNTIME_JAR);
            if (!runtimeJar.isFile()) {
                Log.w(TAG, "Hook runtime jar missing: " + RUNTIME_JAR);
                return;
            }

            PackageManager pm = appContext.getPackageManager();
            if (pm == null) {
                return;
            }
            ApplicationInfo moduleAppInfo;
            try {
                moduleAppInfo = pm.getApplicationInfo(PLE_PACKAGE, 0);
            } catch (PackageManager.NameNotFoundException e) {
                Log.d(TAG, "PixelLauncherEnhanced package not installed");
                return;
            }
            if (moduleAppInfo == null || !moduleAppInfo.enabled || moduleAppInfo.sourceDir == null) {
                Log.d(TAG, "PixelLauncherEnhanced package disabled");
                return;
            }

            ClassLoader bootParent = Object.class.getClassLoader();
            PathClassLoader runtimeLoader = new PathClassLoader(RUNTIME_JAR, bootParent);
            Class<?> entryClass = runtimeLoader.loadClass(ENTRY_CLASS);
            Method initMethod = entryClass.getMethod(
                    "init",
                    Context.class,
                    String.class,
                    String.class,
                    ApplicationInfo.class,
                    ApplicationInfo.class,
                    ClassLoader.class);
            initMethod.invoke(
                    null,
                    appContext,
                    targetAppInfo.packageName,
                    processName,
                    targetAppInfo,
                    moduleAppInfo,
                    targetClassLoader);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to bootstrap PixelLauncherEnhanced runtime", t);
        }
    }
}
