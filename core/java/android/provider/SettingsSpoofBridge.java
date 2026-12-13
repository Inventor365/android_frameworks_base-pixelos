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

package android.provider;

import android.annotation.NonNull;
import android.annotation.Nullable;

import java.lang.reflect.Field;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

/**
 * In-process bridge between {@code system_server}'s AppHidePolicyService and
 * {@code SettingsProvider} (both running in {@code android:process="system"}).
 * Avoids Binder IPC overhead on hot SettingsProvider {@code call()} and {@code query()} paths.
 *
 * @hide
 */
public final class SettingsSpoofBridge {

    /** @hide */
    public static final String DB_GLOBAL = "global";
    /** @hide */
    public static final String DB_SECURE = "secure";
    /** @hide */
    public static final String DB_SYSTEM = "system";

    /**
     * Policy provider installed by {@code AppHidePolicyService} in {@code system_server}.
     *
     * @hide
     */
    public interface Provider {
        /** Fast check: true iff {@code callerPackage} has any settings overrides configured. */
        boolean hasSettingsSpoof(@NonNull String callerPackage);

        /**
         * Resolves a spoofed setting for {@code callerPackage}.
         *
         * @param outValue single-element array receiving the replacement value (may be {@code null})
         * @return {@code true} if an override matched (including explicit {@code null} overrides)
         */
        boolean getSpoofedSetting(@NonNull String callerPackage, @NonNull String name,
                @NonNull String database, @NonNull String[] outValue);
    }

    private static volatile Provider sProvider;

    private static final Set<String> sMovedToGlobal;
    private static final Set<String> sMovedToSecure;
    private static final Set<String> sMovedToSystem;

    static {
        Set<String> toGlobal = new HashSet<>();
        addStaticStringCollection(Settings.Secure.class, "MOVED_TO_GLOBAL", toGlobal);
        addStaticStringCollection(Settings.System.class, "MOVED_TO_GLOBAL", toGlobal);
        addStaticStringCollection(Settings.System.class, "MOVED_TO_SECURE_THEN_GLOBAL", toGlobal);
        sMovedToGlobal = Collections.unmodifiableSet(toGlobal);

        Set<String> toSecure = new HashSet<>();
        addStaticStringCollection(Settings.Global.class, "MOVED_TO_SECURE", toSecure);
        addStaticStringCollection(Settings.System.class, "MOVED_TO_SECURE", toSecure);
        sMovedToSecure = Collections.unmodifiableSet(toSecure);

        Set<String> toSystem = new HashSet<>();
        addStaticStringCollection(Settings.Global.class, "MOVED_TO_SYSTEM", toSystem);
        sMovedToSystem = Collections.unmodifiableSet(toSystem);
    }

    @SuppressWarnings("unchecked")
    private static void addStaticStringCollection(Class<?> clazz, String fieldName,
            Set<String> out) {
        try {
            Field f = clazz.getDeclaredField(fieldName);
            f.setAccessible(true);
            Object obj = f.get(null);
            if (obj instanceof Collection<?>) {
                for (Object item : (Collection<?>) obj) {
                    if (item instanceof String) {
                        out.add((String) item);
                    }
                }
            }
        } catch (Throwable ignored) {
            // Field may not exist on all builds
        }
    }

    private SettingsSpoofBridge() {}

    /** @hide */
    public static void setProvider(@Nullable Provider provider) {
        sProvider = provider;
    }

    /** @hide */
    @Nullable
    public static Provider getProvider() {
        return sProvider;
    }

    /**
     * Canonicalizes a settings database name according to AOSP {@code MOVED_TO_*} tables,
     * matching HMA-OSS {@code ContentProviderUtils.getOverriddenDatabaseName}.
     *
     * @hide
     */
    @NonNull
    public static String canonicalizeDatabase(@NonNull String database, @Nullable String name) {
        if (name == null) return database;
        if (sMovedToGlobal.contains(name)) return DB_GLOBAL;
        if (sMovedToSecure.contains(name)) return DB_SECURE;
        if (sMovedToSystem.contains(name)) return DB_SYSTEM;
        return database;
    }
}
