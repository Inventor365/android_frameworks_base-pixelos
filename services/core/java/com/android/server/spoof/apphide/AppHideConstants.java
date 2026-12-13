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

package com.android.server.spoof.apphide;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Shared constants for the ROM-native App List Hiding engine (HMA-OSS v95 schema compatible).
 */
public final class AppHideConstants {

    private AppHideConstants() {}

    public static final int CONFIG_VERSION = 95;
    public static final String MASTER_ENABLED_SETTING = "spoof_apphide_enabled";

    public static final String GMS_PACKAGE_NAME = "com.google.android.gms";
    public static final String GSF_PACKAGE_NAME = "com.google.android.gsf";
    public static final String VENDING_PACKAGE_NAME = "com.android.vending";

    public static final Set<String> GMS_PACKAGES = Set.of(
            GMS_PACKAGE_NAME,
            GSF_PACKAGE_NAME
    );

    /** Play services modules (dynamite_*, policy_*): separate packages installed under /data. */
    public static final String GMS_MODULE_PREFIX = GMS_PACKAGE_NAME + ".";

    public static boolean isGmsModule(String packageName) {
        return packageName.startsWith(GMS_MODULE_PREFIX);
    }

    public static final String SETTINGS_GLOBAL = "global";
    public static final String SETTINGS_SYSTEM = "system";
    public static final String SETTINGS_SECURE = "secure";

    public static final int FAKE_INSTALL_SOURCE_DISABLED = 0;
    public static final int FAKE_INSTALL_SOURCE_USER = 1;
    public static final int FAKE_INSTALL_SOURCE_SYSTEM = 2;

    public static final String GBOARD_PACKAGE_NAME = "com.google.android.inputmethod.latin";
    public static final String GBOARD_CLASS_NAME =
            "com.google.android.inputmethod.latin.LatinIME";

    public static final String ACTION_USB_STATE = "android.hardware.usb.action.USB_STATE";
    public static final String USB_FUNCTION_ADB = "adb";

    // Restricted Zygote GIDs matching HMA-OSS Constants.GID_PAIRS
    public static final int SDCARD_RW_GID = 1015;
    public static final int MEDIA_RW_GID = 1023;
    public static final int PACKAGE_INFO_GID = 1032;
    public static final int EXTERNAL_STORAGE_GID = 1077;
    public static final int EXT_DATA_RW_GID = 1078;
    public static final int EXT_OBB_RW_GID = 1079;
    public static final int INET_GID = 3003;
    public static final int APP_ZYGOTE_GID = 3009; // AID_READPROC + FLAG_USE_APP_ZYGOTE toggle
    public static final int SHARED_USER_GID = 9997;

    public static final Map<String, Integer> GID_PAIRS;
    public static final Set<Integer> ALLOWED_RESTRICTED_GIDS;

    static {
        Map<String, Integer> map = new LinkedHashMap<>();
        map.put("SDCARD_RW_GID", SDCARD_RW_GID);
        map.put("MEDIA_RW_GID", MEDIA_RW_GID);
        map.put("PACKAGE_INFO_GID", PACKAGE_INFO_GID);
        map.put("EXTERNAL_STORAGE_GID", EXTERNAL_STORAGE_GID);
        map.put("EXT_DATA_RW_GID", EXT_DATA_RW_GID);
        map.put("EXT_OBB_RW_GID", EXT_OBB_RW_GID);
        map.put("INET_GID", INET_GID);
        map.put("SHARED_USER_GID", SHARED_USER_GID);
        map.put("APP_ZYGOTE_GID", APP_ZYGOTE_GID);
        GID_PAIRS = Collections.unmodifiableMap(map);
        ALLOWED_RESTRICTED_GIDS = Set.copyOf(map.values());
    }

    /**
     * Core system packages that must never be hidden as targets or restricted as callers.
     */
    public static final Set<String> PACKAGES_SHOULD_NOT_HIDE = Set.of(
            "android",
            "android.media",
            "android.uid.system",
            "android.uid.shell",
            "android.uid.systemui",
            "com.android.permissioncontroller",
            "com.android.providers.downloads",
            "com.android.providers.downloads.ui",
            "com.android.providers.media",
            "com.android.providers.media.module",
            "com.android.providers.settings",
            "com.google.android.providers.media.module",
            "com.google.android.permissioncontroller",
            "com.miui.securitycenter",
            "com.android.settings"
    );
}
