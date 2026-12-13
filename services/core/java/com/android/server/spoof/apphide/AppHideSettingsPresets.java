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

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.provider.Settings;

import com.android.server.spoof.apphide.AppHideConfig.ReplacementItem;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Built-in settings presets matching HMA-OSS {@code SettingsPresets} verbatim.
 */
public final class AppHideSettingsPresets {

    public static final String PRESET_DEV_OPTIONS = "dev_options";
    public static final String PRESET_ACCESSIBILITY = "accessibility";
    public static final String PRESET_INPUT_METHOD = "input_method";

    private static final Map<String, List<ReplacementItem>> PRESETS;

    static {
        Map<String, List<ReplacementItem>> map = new LinkedHashMap<>();

        // DeveloperOptionsPreset
        map.put(PRESET_DEV_OPTIONS, List.of(
                new ReplacementItem(Settings.Global.ADB_ENABLED, "0",
                        AppHideConstants.SETTINGS_GLOBAL),
                new ReplacementItem("adb_wifi_enabled", "0",
                        AppHideConstants.SETTINGS_GLOBAL),
                new ReplacementItem(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, "0",
                        AppHideConstants.SETTINGS_GLOBAL),
                new ReplacementItem("hidden_api_policy", null,
                        AppHideConstants.SETTINGS_GLOBAL),
                new ReplacementItem(Settings.Secure.ALLOW_MOCK_LOCATION, "0",
                        AppHideConstants.SETTINGS_SECURE)
        ));

        // AccessibilityPreset
        map.put(PRESET_ACCESSIBILITY, List.of(
                new ReplacementItem(Settings.Secure.ACCESSIBILITY_ENABLED, "0",
                        AppHideConstants.SETTINGS_SECURE),
                new ReplacementItem(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "",
                        AppHideConstants.SETTINGS_SECURE)
        ));

        // InputMethodPreset
        map.put(PRESET_INPUT_METHOD, List.of(
                new ReplacementItem(Settings.Secure.DEFAULT_INPUT_METHOD,
                        AppHideConstants.GBOARD_PACKAGE_NAME + "/"
                                + AppHideConstants.GBOARD_CLASS_NAME,
                        AppHideConstants.SETTINGS_SECURE),
                new ReplacementItem(Settings.Secure.TTS_DEFAULT_SYNTH,
                        "com.google.android.tts",
                        AppHideConstants.SETTINGS_SECURE)
        ));

        PRESETS = Collections.unmodifiableMap(map);
    }

    private AppHideSettingsPresets() {}

    @NonNull
    public static Set<String> getPresetNames() {
        return PRESETS.keySet();
    }

    @Nullable
    public static List<ReplacementItem> getItems(@NonNull String presetName) {
        return PRESETS.get(presetName);
    }

    @Nullable
    public static ReplacementItem findReplacement(@NonNull String presetName,
            @NonNull String settingName, @NonNull String canonicalDatabase) {
        List<ReplacementItem> items = PRESETS.get(presetName);
        if (items == null) return null;
        for (int i = 0; i < items.size(); i++) {
            ReplacementItem item = items.get(i);
            if (item.name.equals(settingName) && item.database.equals(canonicalDatabase)) {
                return item;
            }
        }
        return null;
    }
}
