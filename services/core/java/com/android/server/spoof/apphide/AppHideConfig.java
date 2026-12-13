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

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Full HMA-OSS v95 JSON-compatible configuration model.
 * Parses and serializes {@code v10.1-HMA-OOS-meow.json} and standard HMA-OSS backups verbatim.
 */
public final class AppHideConfig {

    public int configVersion = AppHideConstants.CONFIG_VERSION;
    public boolean detailLog = false;
    public boolean errorOnlyLog = false;
    public int maxLogSize = 512;
    public boolean forceMountData = true;
    public boolean disableActivityLaunchProtection = false;
    public boolean altAppDataIsolation = false;
    public boolean altVoldAppDataIsolation = false;
    public boolean skipSystemAppDataIsolation = true;

    @Nullable
    public AppConfig defaultConfig = null;

    public final Set<String> ignoredPackagesForPresets = new LinkedHashSet<>();
    public final Set<String> unrestrictedCallers = new LinkedHashSet<>();
    public final Map<String, Template> templates = new LinkedHashMap<>();
    public final Map<String, SettingsTemplate> settingsTemplates = new LinkedHashMap<>();
    public final List<HookItem> disabledHooks = new ArrayList<>();
    public final Map<String, AppConfig> scope = new LinkedHashMap<>();

    public static final class Template {
        public final boolean isWhitelist;
        public final Set<String> appList;

        public Template(boolean isWhitelist, @NonNull Collection<String> appList) {
            this.isWhitelist = isWhitelist;
            this.appList = Collections.unmodifiableSet(new LinkedHashSet<>(appList));
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("isWhitelist", isWhitelist);
            obj.put("appList", toStringArray(appList));
            return obj;
        }

        public static Template fromJson(JSONObject obj) {
            boolean wl = obj.optBoolean("isWhitelist", false);
            Set<String> apps = readStringSet(obj.optJSONArray("appList"));
            return new Template(wl, apps);
        }
    }

    public static final class ReplacementItem {
        @NonNull
        public final String name;
        @Nullable
        public final String value;
        @NonNull
        public final String database;

        public ReplacementItem(@NonNull String name, @Nullable String value,
                @NonNull String database) {
            this.name = Objects.requireNonNull(name);
            this.value = value;
            this.database = database != null ? database : AppHideConstants.SETTINGS_GLOBAL;
        }

        public ReplacementItem(@NonNull String name, @Nullable String value) {
            this(name, value, AppHideConstants.SETTINGS_GLOBAL);
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("name", name);
            obj.put("value", value != null ? value : JSONObject.NULL);
            obj.put("database", database);
            return obj;
        }

        @Nullable
        public static ReplacementItem fromJson(JSONObject obj) {
            String name = obj.optString("name", null);
            if (name == null || name.isEmpty()) return null;
            String value = obj.isNull("value") ? null : obj.optString("value", null);
            String database = obj.optString("database", AppHideConstants.SETTINGS_GLOBAL);
            if (database.isEmpty()) database = AppHideConstants.SETTINGS_GLOBAL;
            return new ReplacementItem(name, value, database);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof ReplacementItem)) return false;
            ReplacementItem that = (ReplacementItem) o;
            return name.equals(that.name)
                    && Objects.equals(value, that.value)
                    && database.equals(that.database);
        }

        @Override
        public int hashCode() {
            return Objects.hash(name, value, database);
        }
    }

    public static final class SettingsTemplate {
        public final List<ReplacementItem> settingsList;

        public SettingsTemplate() {
            this.settingsList = Collections.emptyList();
        }

        public SettingsTemplate(@NonNull Collection<ReplacementItem> items) {
            // Preserve order while deduplicating exact items
            this.settingsList = Collections.unmodifiableList(
                    new ArrayList<>(new LinkedHashSet<>(items)));
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            JSONArray arr = new JSONArray();
            for (ReplacementItem item : settingsList) {
                arr.put(item.toJson());
            }
            obj.put("settingsList", arr);
            return obj;
        }

        public static SettingsTemplate fromJson(@Nullable JSONObject obj) {
            if (obj == null) return new SettingsTemplate();
            JSONArray arr = obj.optJSONArray("settingsList");
            if (arr == null || arr.length() == 0) return new SettingsTemplate();
            List<ReplacementItem> items = new ArrayList<>(arr.length());
            for (int i = 0; i < arr.length(); i++) {
                JSONObject itemObj = arr.optJSONObject(i);
                if (itemObj != null) {
                    ReplacementItem item = ReplacementItem.fromJson(itemObj);
                    if (item != null) items.add(item);
                }
            }
            return new SettingsTemplate(items);
        }
    }

    public static final class HookItem {
        public final String className;
        public final String methodName;
        public final int argumentCount;

        public HookItem(String className, String methodName, int argumentCount) {
            this.className = className != null ? className : "";
            this.methodName = methodName != null ? methodName : "";
            this.argumentCount = argumentCount;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("className", className);
            obj.put("methodName", methodName);
            obj.put("argumentCount", argumentCount);
            return obj;
        }

        public static HookItem fromJson(JSONObject obj) {
            return new HookItem(
                    obj.optString("className", ""),
                    obj.optString("methodName", ""),
                    obj.optInt("argumentCount", -1));
        }
    }

    public static final class AppConfig {
        public boolean useWhitelist = false;
        public boolean excludeSystemApps = true;
        public boolean hideInstallationSource = false;
        public boolean hideSystemInstallationSource = false;
        public boolean excludeTargetInstallationSource = false;
        public boolean invertActivityLaunchProtection = false;
        public boolean excludeVoldIsolation = false;
        public final List<Integer> restrictedZygotePermissions = new ArrayList<>();
        public final Set<String> applyTemplates = new LinkedHashSet<>();
        public final Set<String> applyPresets = new LinkedHashSet<>();
        public final Set<String> applySettingTemplates = new LinkedHashSet<>();
        public final Set<String> applySettingsPresets = new LinkedHashSet<>();
        public SettingsTemplate extraSettings = new SettingsTemplate();
        public final Set<String> extraAppList = new LinkedHashSet<>();
        public final Set<String> extraOppositeAppList = new LinkedHashSet<>();

        public boolean hasAnySettingsReplacement() {
            return !applySettingsPresets.isEmpty()
                    || !applySettingTemplates.isEmpty()
                    || !extraSettings.settingsList.isEmpty();
        }

        public AppConfig copy() {
            AppConfig c = new AppConfig();
            c.useWhitelist = this.useWhitelist;
            c.excludeSystemApps = this.excludeSystemApps;
            c.hideInstallationSource = this.hideInstallationSource;
            c.hideSystemInstallationSource = this.hideSystemInstallationSource;
            c.excludeTargetInstallationSource = this.excludeTargetInstallationSource;
            c.invertActivityLaunchProtection = this.invertActivityLaunchProtection;
            c.excludeVoldIsolation = this.excludeVoldIsolation;
            c.restrictedZygotePermissions.addAll(this.restrictedZygotePermissions);
            c.applyTemplates.addAll(this.applyTemplates);
            c.applyPresets.addAll(this.applyPresets);
            c.applySettingTemplates.addAll(this.applySettingTemplates);
            c.applySettingsPresets.addAll(this.applySettingsPresets);
            c.extraSettings = new SettingsTemplate(this.extraSettings.settingsList);
            c.extraAppList.addAll(this.extraAppList);
            c.extraOppositeAppList.addAll(this.extraOppositeAppList);
            return c;
        }

        public JSONObject toJson() throws JSONException {
            JSONObject obj = new JSONObject();
            obj.put("useWhitelist", useWhitelist);
            obj.put("excludeSystemApps", excludeSystemApps);
            obj.put("hideInstallationSource", hideInstallationSource);
            obj.put("hideSystemInstallationSource", hideSystemInstallationSource);
            obj.put("excludeTargetInstallationSource", excludeTargetInstallationSource);
            obj.put("invertActivityLaunchProtection", invertActivityLaunchProtection);
            obj.put("excludeVoldIsolation", excludeVoldIsolation);
            JSONArray gids = new JSONArray();
            for (Integer gid : restrictedZygotePermissions) {
                gids.put(gid);
            }
            obj.put("restrictedZygotePermissions", gids);
            obj.put("applyTemplates", toStringArray(applyTemplates));
            obj.put("applyPresets", toStringArray(applyPresets));
            obj.put("applySettingTemplates", toStringArray(applySettingTemplates));
            obj.put("applySettingsPresets", toStringArray(applySettingsPresets));
            obj.put("extraSettings", extraSettings.toJson());
            obj.put("extraAppList", toStringArray(extraAppList));
            obj.put("extraOppositeAppList", toStringArray(extraOppositeAppList));
            return obj;
        }

        public static AppConfig fromJson(@NonNull JSONObject obj) {
            AppConfig c = new AppConfig();
            c.useWhitelist = obj.optBoolean("useWhitelist", false);
            c.excludeSystemApps = obj.optBoolean("excludeSystemApps", true);
            c.hideInstallationSource = obj.optBoolean("hideInstallationSource", false);
            c.hideSystemInstallationSource = obj.optBoolean("hideSystemInstallationSource", false);
            c.excludeTargetInstallationSource =
                    obj.optBoolean("excludeTargetInstallationSource", false);
            c.invertActivityLaunchProtection =
                    obj.optBoolean("invertActivityLaunchProtection", false);
            c.excludeVoldIsolation = obj.optBoolean("excludeVoldIsolation", false);
            JSONArray gids = obj.optJSONArray("restrictedZygotePermissions");
            if (gids != null) {
                for (int i = 0; i < gids.length(); i++) {
                    c.restrictedZygotePermissions.add(gids.optInt(i));
                }
            }
            c.applyTemplates.addAll(readStringSet(obj.optJSONArray("applyTemplates")));
            c.applyPresets.addAll(readStringSet(obj.optJSONArray("applyPresets")));
            c.applySettingTemplates.addAll(
                    readStringSet(obj.optJSONArray("applySettingTemplates")));
            c.applySettingsPresets.addAll(
                    readStringSet(obj.optJSONArray("applySettingsPresets")));
            c.extraSettings = SettingsTemplate.fromJson(obj.optJSONObject("extraSettings"));
            c.extraAppList.addAll(readStringSet(obj.optJSONArray("extraAppList")));
            c.extraOppositeAppList.addAll(
                    readStringSet(obj.optJSONArray("extraOppositeAppList")));
            return c;
        }
    }

    /**
     * Cleans empty templates and dangling template/preset references, matching HMA-OSS
     * {@code Utils.cleanRemnantsFromConfig}.
     */
    public void cleanRemnants(@NonNull Set<String> validAppPresets,
            @NonNull Set<String> validSettingsPresets) {
        templates.entrySet().removeIf(e -> e.getValue().appList.isEmpty());
        settingsTemplates.entrySet().removeIf(e -> e.getValue().settingsList.isEmpty());

        for (AppConfig app : scope.values()) {
            cleanAppConfig(app, validAppPresets, validSettingsPresets);
        }
        if (defaultConfig != null) {
            cleanAppConfig(defaultConfig, validAppPresets, validSettingsPresets);
        }
    }

    private void cleanAppConfig(AppConfig app, Set<String> validAppPresets,
            Set<String> validSettingsPresets) {
        app.applyTemplates.removeIf(t -> !templates.containsKey(t));
        app.applyPresets.removeIf(p -> !validAppPresets.contains(p));
        app.applySettingTemplates.removeIf(t -> !settingsTemplates.containsKey(t));
        app.applySettingsPresets.removeIf(p -> !validSettingsPresets.contains(p));
    }

    public AppHideConfig copy() {
        try {
            return parse(toJsonString());
        } catch (JSONException e) {
            return new AppHideConfig();
        }
    }

    @NonNull
    public static AppHideConfig parse(@NonNull String json) throws JSONException {
        JSONObject root = new JSONObject(json);
        AppHideConfig cfg = new AppHideConfig();
        cfg.configVersion = root.optInt("configVersion", AppHideConstants.CONFIG_VERSION);
        cfg.detailLog = root.optBoolean("detailLog", false);
        cfg.errorOnlyLog = root.optBoolean("errorOnlyLog", false);
        cfg.maxLogSize = root.optInt("maxLogSize", 512);
        cfg.forceMountData = root.optBoolean("forceMountData", true);
        cfg.disableActivityLaunchProtection =
                root.optBoolean("disableActivityLaunchProtection", false);
        cfg.altAppDataIsolation = root.optBoolean("altAppDataIsolation", false);
        cfg.altVoldAppDataIsolation = root.optBoolean("altVoldAppDataIsolation", false);
        cfg.skipSystemAppDataIsolation = root.optBoolean("skipSystemAppDataIsolation", true);

        if (!root.isNull("defaultConfig")) {
            JSONObject defObj = root.optJSONObject("defaultConfig");
            if (defObj != null) {
                cfg.defaultConfig = AppConfig.fromJson(defObj);
            }
        }

        cfg.ignoredPackagesForPresets.addAll(
                readStringSet(root.optJSONArray("ignoredPackagesForPresets")));
        cfg.unrestrictedCallers.addAll(
                readStringSet(root.optJSONArray("unrestrictedCallers")));

        JSONObject templatesObj = root.optJSONObject("templates");
        if (templatesObj != null) {
            Iterator<String> it = templatesObj.keys();
            while (it.hasNext()) {
                String name = it.next();
                JSONObject tplObj = templatesObj.optJSONObject(name);
                if (tplObj != null) {
                    cfg.templates.put(name, Template.fromJson(tplObj));
                }
            }
        }

        JSONObject settingsTplObj = root.optJSONObject("settingsTemplates");
        if (settingsTplObj != null) {
            Iterator<String> it = settingsTplObj.keys();
            while (it.hasNext()) {
                String name = it.next();
                JSONObject stObj = settingsTplObj.optJSONObject(name);
                if (stObj != null) {
                    cfg.settingsTemplates.put(name, SettingsTemplate.fromJson(stObj));
                }
            }
        }

        JSONArray hooksArr = root.optJSONArray("disabledHooks");
        if (hooksArr != null) {
            for (int i = 0; i < hooksArr.length(); i++) {
                JSONObject hObj = hooksArr.optJSONObject(i);
                if (hObj != null) {
                    cfg.disabledHooks.add(HookItem.fromJson(hObj));
                }
            }
        }

        JSONObject scopeObj = root.optJSONObject("scope");
        if (scopeObj != null) {
            Iterator<String> it = scopeObj.keys();
            while (it.hasNext()) {
                String pkg = it.next();
                JSONObject appObj = scopeObj.optJSONObject(pkg);
                if (appObj != null) {
                    cfg.scope.put(pkg, AppConfig.fromJson(appObj));
                }
            }
        }

        return cfg;
    }

    @NonNull
    public JSONObject toJson() throws JSONException {
        JSONObject root = new JSONObject();
        root.put("configVersion", configVersion);
        root.put("detailLog", detailLog);
        root.put("errorOnlyLog", errorOnlyLog);
        root.put("maxLogSize", maxLogSize);
        root.put("forceMountData", forceMountData);
        root.put("disableActivityLaunchProtection", disableActivityLaunchProtection);
        root.put("altAppDataIsolation", altAppDataIsolation);
        root.put("altVoldAppDataIsolation", altVoldAppDataIsolation);
        root.put("skipSystemAppDataIsolation", skipSystemAppDataIsolation);
        root.put("defaultConfig", defaultConfig != null ? defaultConfig.toJson() : JSONObject.NULL);
        root.put("ignoredPackagesForPresets", toStringArray(ignoredPackagesForPresets));
        if (!unrestrictedCallers.isEmpty()) {
            root.put("unrestrictedCallers", toStringArray(unrestrictedCallers));
        }

        JSONObject tplObj = new JSONObject();
        for (Map.Entry<String, Template> e : templates.entrySet()) {
            tplObj.put(e.getKey(), e.getValue().toJson());
        }
        root.put("templates", tplObj);

        JSONObject stObj = new JSONObject();
        for (Map.Entry<String, SettingsTemplate> e : settingsTemplates.entrySet()) {
            stObj.put(e.getKey(), e.getValue().toJson());
        }
        root.put("settingsTemplates", stObj);

        JSONArray hooksArr = new JSONArray();
        for (HookItem h : disabledHooks) {
            hooksArr.put(h.toJson());
        }
        root.put("disabledHooks", hooksArr);

        JSONObject scopeObj = new JSONObject();
        for (Map.Entry<String, AppConfig> e : scope.entrySet()) {
            scopeObj.put(e.getKey(), e.getValue().toJson());
        }
        root.put("scope", scopeObj);

        return root;
    }

    @NonNull
    public String toJsonString() throws JSONException {
        return toJson().toString();
    }

    private static JSONArray toStringArray(Collection<String> values) {
        JSONArray arr = new JSONArray();
        for (String v : values) {
            if (v != null) arr.put(v);
        }
        return arr;
    }

    private static Set<String> readStringSet(@Nullable JSONArray arr) {
        Set<String> set = new LinkedHashSet<>();
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                if (!arr.isNull(i)) {
                    String s = arr.optString(i, null);
                    if (s != null && !s.isEmpty()) {
                        set.add(s);
                    }
                }
            }
        }
        return set;
    }
}
