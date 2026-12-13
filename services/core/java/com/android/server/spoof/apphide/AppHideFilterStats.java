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

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Thread-safe per-caller filter statistics (matching HMA-OSS {@code FilterHolder}).
 */
public final class AppHideFilterStats {

    public enum FilterType {
        PACKAGE_MANAGER,
        ACTIVITY_LAUNCH,
        INSTALLER,
        SETTINGS,
        OTHERS
    }

    private final Object mLock = new Object();
    private final Map<String, Map<FilterType, Integer>> mCounts = new LinkedHashMap<>();
    private int mTotalCount = 0;

    /**
     * Increments the filter count for {@code caller}. Returns the new total count.
     */
    public int increment(@Nullable String caller, int amount, @NonNull FilterType type) {
        if (caller == null || amount <= 0) return mTotalCount;
        synchronized (mLock) {
            Map<FilterType, Integer> perCaller = mCounts.computeIfAbsent(
                    caller, k -> new LinkedHashMap<>());
            int prev = perCaller.getOrDefault(type, 0);
            perCaller.put(type, prev + amount);
            mTotalCount += amount;
            return mTotalCount;
        }
    }

    public int getTotalCount() {
        synchronized (mLock) {
            return mTotalCount;
        }
    }

    public void retainOnly(@NonNull Collection<String> keys) {
        synchronized (mLock) {
            mCounts.keySet().removeIf(k -> !keys.contains(k));
            recomputeTotalLocked();
        }
    }

    public void clear() {
        synchronized (mLock) {
            mCounts.clear();
            mTotalCount = 0;
        }
    }

    private void recomputeTotalLocked() {
        int total = 0;
        for (Map<FilterType, Integer> perCaller : mCounts.values()) {
            for (Integer count : perCaller.values()) {
                total += count;
            }
        }
        mTotalCount = total;
    }

    @NonNull
    public String toJsonString() {
        synchronized (mLock) {
            try {
                JSONObject root = new JSONObject();
                JSONObject filterCounts = new JSONObject();
                for (Map.Entry<String, Map<FilterType, Integer>> e : mCounts.entrySet()) {
                    JSONObject inner = new JSONObject();
                    for (Map.Entry<FilterType, Integer> te : e.getValue().entrySet()) {
                        inner.put(te.getKey().name(), te.getValue());
                    }
                    filterCounts.put(e.getKey(), inner);
                }
                root.put("filterCounts", filterCounts);
                root.put("totalCount", mTotalCount);
                return root.toString();
            } catch (JSONException e) {
                return "{\"filterCounts\":{},\"totalCount\":0}";
            }
        }
    }

    public void loadFromJson(@NonNull String json) {
        try {
            JSONObject root = new JSONObject(json);
            JSONObject fc = root.optJSONObject("filterCounts");
            if (fc == null) return;
            synchronized (mLock) {
                mCounts.clear();
                Iterator<String> pkgIt = fc.keys();
                while (pkgIt.hasNext()) {
                    String pkg = pkgIt.next();
                    JSONObject inner = fc.optJSONObject(pkg);
                    if (inner == null) continue;
                    Map<FilterType, Integer> perCaller = new LinkedHashMap<>();
                    Iterator<String> typeIt = inner.keys();
                    while (typeIt.hasNext()) {
                        String typeName = typeIt.next();
                        try {
                            FilterType type = FilterType.valueOf(typeName);
                            int count = inner.optInt(typeName, 0);
                            if (count > 0) {
                                perCaller.put(type, count);
                            }
                        } catch (IllegalArgumentException ignored) {
                        }
                    }
                    if (!perCaller.isEmpty()) {
                        mCounts.put(pkg, perCaller);
                    }
                }
                recomputeTotalLocked();
            }
        } catch (JSONException ignored) {
        }
    }
}
