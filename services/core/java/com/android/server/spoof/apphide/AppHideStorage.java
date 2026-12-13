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
import android.os.FileUtils;
import android.system.ErrnoException;
import android.system.Os;
import android.util.Slog;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/**
 * Atomic file storage under {@code /data/system/pkg_visibility/} (mode 0700, owned by system).
 * Completely inaccessible to untrusted_app and unrestricted by SettingsState's 32KB string cap.
 */
public final class AppHideStorage {
    private static final String TAG = "AppHideStorage";

    private static final String DATA_DIR_PATH = "/data/system/pkg_visibility";
    private static final String CONFIG_FILE_NAME = "config.json";
    private static final String PRESET_CACHE_FILE_NAME = "preset_cache.json";
    private static final String STATS_FILE_NAME = "filter_stats.json";
    private static final String PRIORITY_FILTER_FILE_NAME = "priority_filter";

    private final File mDataDir;
    private final File mConfigFile;
    private final File mPresetCacheFile;
    private final File mStatsFile;
    private final File mPriorityFilterFile;

    public AppHideStorage() {
        this(new File(DATA_DIR_PATH));
    }

    public AppHideStorage(@NonNull File dataDir) {
        mDataDir = dataDir;
        mConfigFile = new File(mDataDir, CONFIG_FILE_NAME);
        mPresetCacheFile = new File(mDataDir, PRESET_CACHE_FILE_NAME);
        mStatsFile = new File(mDataDir, STATS_FILE_NAME);
        mPriorityFilterFile = new File(mDataDir, PRIORITY_FILTER_FILE_NAME);
    }

    public boolean ensureInitialized() {
        try {
            if (!mDataDir.exists() && !mDataDir.mkdirs()) {
                Slog.e(TAG, "Failed to create data directory: " + mDataDir);
                return false;
            }
            try {
                Os.chmod(mDataDir.getAbsolutePath(), 0700);
            } catch (ErrnoException ignored) {
            }
            return true;
        } catch (Throwable t) {
            Slog.e(TAG, "Error initializing storage dir", t);
            return false;
        }
    }

    @Nullable
    public String readConfigJson() {
        return readFileUtf8(mConfigFile);
    }

    public boolean writeConfigJson(@NonNull String json) {
        return writeFileAtomic(mConfigFile, json);
    }

    @Nullable
    public String readPresetCacheJson() {
        return readFileUtf8(mPresetCacheFile);
    }

    public boolean writePresetCacheJson(@NonNull String json) {
        return writeFileAtomic(mPresetCacheFile, json);
    }

    @Nullable
    public String readStatsJson() {
        return readFileUtf8(mStatsFile);
    }

    public boolean writeStatsJson(@NonNull String json) {
        return writeFileAtomic(mStatsFile, json);
    }

    public boolean writePriorityFilter(@NonNull String content) {
        return writeFileAtomic(mPriorityFilterFile, content);
    }

    @Nullable
    private String readFileUtf8(File file) {
        if (!file.exists()) return null;
        try {
            return Files.readString(file.toPath(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            Slog.w(TAG, "Failed to read " + file.getName(), e);
            return null;
        }
    }

    private boolean writeFileAtomic(File target, String content) {
        if (!ensureInitialized()) return false;
        File tmp = new File(target.getParentFile(), target.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(content.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            FileUtils.sync(fos);
        } catch (IOException e) {
            Slog.e(TAG, "Failed to write temp file " + tmp.getName(), e);
            tmp.delete();
            return false;
        }
        try {
            Os.chmod(tmp.getAbsolutePath(), 0600);
        } catch (ErrnoException ignored) {
        }
        if (!tmp.renameTo(target)) {
            Slog.e(TAG, "Failed to rename " + tmp.getName() + " to " + target.getName());
            tmp.delete();
            return false;
        }
        return true;
    }
}
