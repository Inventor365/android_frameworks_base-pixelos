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
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.InstallSourceInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.PackageManagerInternal;
import android.content.pm.SigningInfo;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemProperties;
import android.os.UserHandle;
import android.provider.Settings;
import android.provider.SettingsSpoofBridge;
import android.util.ArraySet;
import android.util.Pair;
import android.util.Slog;

import com.android.internal.os.BackgroundThread;
import com.android.server.LocalServices;
import com.android.server.SystemService;
import com.android.server.AccessibilityManagerInternal;
import com.android.server.pm.AppsFilterBase;
import com.android.server.pm.Computer;
import com.android.server.pm.snapshot.PackageDataSnapshot;
import com.android.server.pm.UserManagerInternal;
import com.android.server.pm.pkg.PackageStateInternal;
import com.android.server.pm.pkg.SharedUserApi;
import com.android.server.spoof.apphide.AppHideConfig.AppConfig;
import com.android.server.spoof.apphide.AppHideConfig.ReplacementItem;
import com.android.server.spoof.apphide.AppHideConfig.SettingsTemplate;
import com.android.server.spoof.apphide.AppHideConfig.Template;
import com.android.server.spoof.apphide.AppHideFilterStats.FilterType;

import org.json.JSONException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * ROM-native App List Hiding & Anti-Detection Policy Service (HMA-OSS v95 feature parity).
 * Runs directly inside {@code system_server} without root, Zygisk, or ART runtime hooks.
 */
public final class AppHidePolicyService extends SystemService
        implements SettingsSpoofBridge.Provider {

    private static final String TAG = "AppHidePolicyService";
    private static final int MAX_CONFIG_BYTES = 4 * 1024 * 1024; // 4 MiB safety cap
    private static final String PROP_APP_DATA_ISOLATION = "persist.zygote.app_data_isolation";
    private static final String PROP_VOLD_APP_DATA_ISOLATION =
            "persist.sys.vold_app_data_isolation_enabled";
    private static final String PROP_FUSE_ENABLED = "persist.sys.fuse";

    private static volatile AppHidePolicyService sInstance;

    private final Context mContext;
    private final Handler mBgHandler;
    private final AppHideStorage mStorage;
    private final AppHidePresetEngine mPresetEngine;
    private final AppHideFilterStats mFilterStats;
    private final Object mConfigLock = new Object();
    private final Object mPresetLock = new Object();

    private volatile boolean mMasterEnabled = true;
    private volatile String mDefaultImePackage = null;
    private volatile PolicySnapshot mSnapshot = PolicySnapshot.EMPTY;
    private volatile PackageManagerInternal mPmInternal;
    private volatile UserManagerInternal mUmInternal;
    private volatile SigningInfo mVendingSigningInfo;
    private volatile int mVendingAppId = -1;
    private volatile boolean mVendingInfoAttempted = false;
    private final Object mPrioritySyncLock = new Object();
    @Nullable
    private String mLastWrittenPriorityFilter = null;
    private final Runnable mPriorityFilterSyncRunnable = this::syncKernelPriorityFilter;

    // Fast per-UID hide cache: callingUid -> (callerPkg, hiddenTargets)
    private static final class UidHideEntry {
        final String callerPkg;
        final Set<String> hiddenTargets = ConcurrentHashMap.newKeySet();

        UidHideEntry(String callerPkg) {
            this.callerPkg = callerPkg;
        }
    }

    private final ConcurrentHashMap<Integer, UidHideEntry> mUidHideCache =
            new ConcurrentHashMap<>();
    // Fast negative cache for UIDs confirmed NOT to have any scope config
    private final Set<Integer> mUnscopedUidCache = ConcurrentHashMap.newKeySet();

    private final InstallSourceInfo mFakeSystemInstallSource = new InstallSourceInfo(
            null, null, null, null, null, PackageInstaller.PACKAGE_SOURCE_UNSPECIFIED);

    /**
     * Immutable policy snapshot published atomically on every config or system-app update.
     */
    private static final class PolicySnapshot {
        static final PolicySnapshot EMPTY = new PolicySnapshot(
                new AppHideConfig(), Collections.emptySet());

        final AppHideConfig config;
        final Set<String> systemApps;
        final Set<String> scopedCallers;
        final Set<String> unrestrictedCallers;
        final Set<String> settingsSpoofedCallers;
        final Set<String> a11ySpoofedCallers;
        final Set<String> imeSpoofedCallers;

        PolicySnapshot(@NonNull AppHideConfig config, @NonNull Set<String> systemApps) {
            this.config = config;
            this.systemApps = Collections.unmodifiableSet(new HashSet<>(systemApps));
            this.scopedCallers = Collections.unmodifiableSet(new HashSet<>(config.scope.keySet()));
            this.unrestrictedCallers = Collections.unmodifiableSet(
                    new HashSet<>(config.unrestrictedCallers));

            Set<String> settingsSet = new HashSet<>();
            Set<String> a11ySet = new HashSet<>();
            Set<String> imeSet = new HashSet<>();
            for (Map.Entry<String, AppConfig> e : config.scope.entrySet()) {
                AppConfig app = e.getValue();
                if (app.hasAnySettingsReplacement()) {
                    settingsSet.add(e.getKey());
                }
                if (app.applySettingsPresets.contains(AppHideSettingsPresets.PRESET_ACCESSIBILITY)) {
                    a11ySet.add(e.getKey());
                }
                if (app.applySettingsPresets.contains(AppHideSettingsPresets.PRESET_INPUT_METHOD)) {
                    imeSet.add(e.getKey());
                }
            }
            this.settingsSpoofedCallers = Collections.unmodifiableSet(settingsSet);
            this.a11ySpoofedCallers = Collections.unmodifiableSet(a11ySet);
            this.imeSpoofedCallers = Collections.unmodifiableSet(imeSet);
        }
    }

    @Nullable
    public static AppHidePolicyService get() {
        return sInstance;
    }

    public AppHidePolicyService(@NonNull Context context) {
        super(context);
        mContext = context;
        mBgHandler = BackgroundThread.getHandler();
        mStorage = new AppHideStorage();
        mPresetEngine = new AppHidePresetEngine();
        mFilterStats = new AppHideFilterStats();
        sInstance = this;
    }

    @Override
    public void onStart() {
        sInstance = this;
        LocalServices.addService(AppHidePolicyService.class, this);
        SettingsSpoofBridge.setProvider(this);
    }

    @Override
    public void onBootPhase(int phase) {
        if (phase == PHASE_SYSTEM_SERVICES_READY) {
            onSystemServicesReady();
        } else if (phase == PHASE_BOOT_COMPLETED) {
            mBgHandler.post(this::onBootCompletedAsync);
        }
    }

    private void onSystemServicesReady() {
        mPmInternal = LocalServices.getService(PackageManagerInternal.class);
        mUmInternal = LocalServices.getService(UserManagerInternal.class);

        mStorage.ensureInitialized();
        refreshMasterToggle();
        refreshDefaultImePackage();
        registerMasterToggleObserver();

        // Load persisted stats, preset cache, and config synchronously before apps launch
        String statsJson = mStorage.readStatsJson();
        if (statsJson != null) {
            mFilterStats.loadFromJson(statsJson);
        }

        String presetCacheJson = mStorage.readPresetCacheJson();
        final boolean hasPresetCache = presetCacheJson != null
                && mPresetEngine.importCacheJson(presetCacheJson);

        Set<String> systemApps = collectSystemApps();
        loadConfigLocked(systemApps);

        registerPackageLifecycleReceiver();

        // Incremental APK preset scan off the boot critical path
        mBgHandler.post(() -> reloadPresetsInternal(!hasPresetCache));
        Slog.i(TAG, "AppHidePolicyService ready (enabled=" + mMasterEnabled
                + ", scoped=" + mSnapshot.scopedCallers.size() + ")");
    }

    private void onBootCompletedAsync() {
        refreshVendingInfo();
        // Refresh system apps set in case overlays/APEX finished staging
        Set<String> sysApps = collectSystemApps();
        synchronized (mConfigLock) {
            publishSnapshotLocked(mSnapshot.config, sysApps);
        }
    }

    private void refreshMasterToggle() {
        try {
            ContentResolver cr = mContext.getContentResolver();
            mMasterEnabled = Settings.System.getIntForUser(
                    cr, AppHideConstants.MASTER_ENABLED_SETTING, 1, UserHandle.USER_SYSTEM) != 0;
        } catch (Throwable t) {
            mMasterEnabled = true;
        }
    }

    private void refreshDefaultImePackage() {
        try {
            ContentResolver cr = mContext.getContentResolver();
            String ime = Settings.Secure.getStringForUser(
                    cr, Settings.Secure.DEFAULT_INPUT_METHOD, UserHandle.USER_SYSTEM);
            mDefaultImePackage = extractPackageFromComponent(ime);
        } catch (Throwable ignored) {
            mDefaultImePackage = null;
        }
    }

    @Nullable
    private static String extractPackageFromComponent(@Nullable String flat) {
        if (flat == null || flat.isEmpty()) return null;
        int slash = flat.indexOf('/');
        return slash > 0 ? flat.substring(0, slash) : flat;
    }

    private boolean isVisibleDefaultImeForCaller(@NonNull String caller, @NonNull String query,
            @NonNull AppConfig appConfig, @NonNull PolicySnapshot snap) {
        // Never hide the package advertised as Settings.Secure.DEFAULT_INPUT_METHOD to this
        // caller (whether spoofed by a settings template or real) — otherwise getPackageInfo()
        // contradicts Settings.Secure.DEFAULT_INPUT_METHOD.
        String[] spoofed = new String[1];
        if (resolveSpoofedSetting(caller, Settings.Secure.DEFAULT_INPUT_METHOD,
                AppHideConstants.SETTINGS_SECURE, appConfig, snap, spoofed)) {
            String spoofedPkg = extractPackageFromComponent(spoofed[0]);
            if (query.equals(spoofedPkg)) return true;
        }
        return query.equals(mDefaultImePackage);
    }

    private void registerMasterToggleObserver() {
        try {
            ContentResolver cr = mContext.getContentResolver();
            cr.registerContentObserver(
                    Settings.System.getUriFor(AppHideConstants.MASTER_ENABLED_SETTING),
                    false,
                    new ContentObserver(mBgHandler) {
                        @Override
                        public void onChange(boolean selfChange) {
                            boolean prev = mMasterEnabled;
                            refreshMasterToggle();
                            if (prev != mMasterEnabled) {
                                clearUidCaches();
                                notifyAccessibilitySpoofChanged(mSnapshot.a11ySpoofedCallers);
                                schedulePriorityFilterSync();
                                Slog.i(TAG, "Master toggle changed: " + mMasterEnabled);
                            }
                        }
                    },
                    UserHandle.USER_ALL);
            cr.registerContentObserver(
                    Settings.Secure.getUriFor(Settings.Secure.DEFAULT_INPUT_METHOD),
                    false,
                    new ContentObserver(mBgHandler) {
                        @Override
                        public void onChange(boolean selfChange) {
                            String prev = mDefaultImePackage;
                            refreshDefaultImePackage();
                            if (!java.util.Objects.equals(prev, mDefaultImePackage)) {
                                clearUidCaches();
                            }
                        }
                    },
                    UserHandle.USER_ALL);
        } catch (Throwable t) {
            Slog.w(TAG, "Failed registering master toggle observer", t);
        }
    }

    private void registerPackageLifecycleReceiver() {
        try {
            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_PACKAGE_ADDED);
            filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            filter.addDataScheme("package");
            mContext.registerReceiverAsUser(new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    Uri data = intent.getData();
                    if (data == null) return;
                    String pkg = data.getSchemeSpecificPart();
                    if (pkg == null || pkg.isEmpty()) return;
                    boolean replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false);
                    String action = intent.getAction();
                    if (Intent.ACTION_PACKAGE_ADDED.equals(action)) {
                        handlePackageAdded(pkg, replacing);
                    } else if (Intent.ACTION_PACKAGE_REMOVED.equals(action)) {
                        handlePackageRemoved(pkg, replacing);
                    }
                }
            }, UserHandle.ALL, filter, null, mBgHandler);
        } catch (Throwable t) {
            Slog.w(TAG, "Failed registering package lifecycle receiver", t);
        }
    }

    private void handlePackageAdded(@NonNull String packageName, boolean replacing) {
        clearUidCaches();
        if (AppHideConstants.VENDING_PACKAGE_NAME.equals(packageName)) {
            mVendingInfoAttempted = false;
            refreshVendingInfo();
        }

        // Incrementally scan new/updated APK into preset cache first so root/shizuku managers
        // are classified before deciding whether to auto-apply defaultConfig.
        PackageManagerInternal pmi = getPmInternal();
        if (pmi != null) {
            ApplicationInfo ai = pmi.getApplicationInfo(
                    packageName, 0L, Process.SYSTEM_UID, UserHandle.USER_SYSTEM);
            if (ai != null) {
                if (isSystemApp(ai) && !mSnapshot.systemApps.contains(packageName)) {
                    synchronized (mConfigLock) {
                        Set<String> sysApps = new HashSet<>(mSnapshot.systemApps);
                        sysApps.add(packageName);
                        publishSnapshotLocked(mSnapshot.config, sysApps);
                    }
                }
                synchronized (mPresetLock) {
                    if (mPresetEngine.onPackageAdded(ai)) {
                        mStorage.writePresetCacheJson(mPresetEngine.exportCacheJson());
                    }
                }
            }
        }

        // Auto-apply defaultConfig to brand new installs (skip core packages, unrestricted
        // callers, and root/shizuku managers so installing a root manager does not blind itself)
        if (!replacing && !AppHideConstants.PACKAGES_SHOULD_NOT_HIDE.contains(packageName)) {
            boolean isManagerTool =
                    mPresetEngine.containsPackage(AppHidePresetEngine.PRESET_ROOT_APPS, packageName)
                            || mPresetEngine.containsPackage(
                                    AppHidePresetEngine.PRESET_SHIZUKU_DHIZUKU, packageName);
            synchronized (mConfigLock) {
                AppHideConfig cur = mSnapshot.config;
                if (cur.defaultConfig != null
                        && !cur.scope.containsKey(packageName)
                        && !cur.unrestrictedCallers.contains(packageName)) {
                    if (isManagerTool) {
                        Slog.i(TAG, "Skipping defaultConfig auto-apply for root/shizuku tool "
                                + packageName);
                    } else {
                        AppHideConfig updated = cur.copy();
                        updated.scope.put(packageName, cur.defaultConfig.copy());
                        saveConfigLocked(updated);
                        Slog.i(TAG, "Auto-applied defaultConfig to newly installed "
                                + packageName);
                    }
                }
            }
        }

        schedulePriorityFilterSync();
    }

    private void handlePackageRemoved(@NonNull String packageName, boolean replacing) {
        clearUidCaches();
        if (replacing) return;
        if (AppHideConstants.VENDING_PACKAGE_NAME.equals(packageName)) {
            mVendingInfoAttempted = false;
            mVendingSigningInfo = null;
            mVendingAppId = -1;
        }

        // Only remove from preset cache if uninstalled across all users
        if (!isPackageInstalledAnyUser(packageName)) {
            synchronized (mPresetLock) {
                if (mPresetEngine.onPackageRemoved(packageName)) {
                    mStorage.writePresetCacheJson(mPresetEngine.exportCacheJson());
                }
            }
        }
        schedulePriorityFilterSync();
    }

    private boolean isPackageInstalledAnyUser(@NonNull String packageName) {
        PackageManagerInternal pmi = getPmInternal();
        if (pmi == null) return false;
        int[] users = getUserIds();
        for (int userId : users) {
            if (pmi.getPackageUid(packageName, 0L, userId) >= 0) {
                return true;
            }
        }
        return false;
    }

    private Set<String> collectSystemApps() {
        Set<String> sysApps = new HashSet<>();
        PackageManagerInternal pmi = getPmInternal();
        if (pmi == null) return sysApps;
        List<ApplicationInfo> apps = pmi.getInstalledApplications(
                0L, UserHandle.USER_SYSTEM, Process.SYSTEM_UID);
        if (apps != null) {
            for (int i = 0; i < apps.size(); i++) {
                ApplicationInfo ai = apps.get(i);
                if (ai != null && ai.packageName != null && isSystemApp(ai)) {
                    sysApps.add(ai.packageName);
                }
            }
        }
        return sysApps;
    }

    private void reloadPresetsInternal(boolean fromScratch) {
        PackageManagerInternal pmi = getPmInternal();
        if (pmi == null) return;
        List<ApplicationInfo> allApps = new ArrayList<>();
        for (int userId : getUserIds()) {
            List<ApplicationInfo> userApps = pmi.getInstalledApplications(
                    0L, userId, Process.SYSTEM_UID);
            if (userApps != null) {
                allApps.addAll(userApps);
            }
        }
        synchronized (mPresetLock) {
            boolean changed = mPresetEngine.reloadPresets(allApps, fromScratch);
            if (changed) {
                mStorage.writePresetCacheJson(mPresetEngine.exportCacheJson());
            }
        }
        clearUidCaches();
        schedulePriorityFilterSync();
        Slog.i(TAG, "Presets reloaded (fromScratch=" + fromScratch + ", scanned="
                + allApps.size() + ")");
    }

    private void loadConfigLocked(@NonNull Set<String> systemApps) {
        synchronized (mConfigLock) {
            String json = mStorage.readConfigJson();
            AppHideConfig parsed = new AppHideConfig();
            if (json != null && !json.isEmpty()) {
                try {
                    parsed = AppHideConfig.parse(json);
                    parsed.cleanRemnants(
                            AppHidePresetEngine.getPresetNames(),
                            AppHideSettingsPresets.getPresetNames());
                    if (parsed.configVersion != AppHideConstants.CONFIG_VERSION) {
                        parsed.configVersion = AppHideConstants.CONFIG_VERSION;
                        mStorage.writeConfigJson(parsed.toJsonString());
                    }
                } catch (Throwable t) {
                    Slog.e(TAG, "Failed parsing config.json, falling back to empty config", t);
                    parsed = new AppHideConfig();
                }
            }
            publishSnapshotLocked(parsed, systemApps);
        }
    }

    private boolean saveConfigLocked(@NonNull AppHideConfig newConfig) {
        newConfig.configVersion = AppHideConstants.CONFIG_VERSION;
        newConfig.cleanRemnants(
                AppHidePresetEngine.getPresetNames(),
                AppHideSettingsPresets.getPresetNames());
        try {
            String serialized = newConfig.toJsonString();
            if (!mStorage.writeConfigJson(serialized)) {
                return false;
            }
        } catch (JSONException e) {
            Slog.e(TAG, "Failed serializing config", e);
            return false;
        }

        Set<String> prevA11y = mSnapshot.a11ySpoofedCallers;
        publishSnapshotLocked(newConfig, mSnapshot.systemApps);
        mFilterStats.retainOnly(newConfig.scope.keySet());
        mBgHandler.post(() -> mStorage.writeStatsJson(mFilterStats.toJsonString()));

        // Notify live AccessibilityManager clients if any app's a11y spoof state toggled
        Set<String> changedA11y = new HashSet<>(prevA11y);
        changedA11y.addAll(mSnapshot.a11ySpoofedCallers);
        notifyAccessibilitySpoofChanged(changedA11y);
        return true;
    }

    private void publishSnapshotLocked(@NonNull AppHideConfig config,
            @NonNull Set<String> systemApps) {
        mSnapshot = new PolicySnapshot(config, systemApps);
        clearUidCaches();
        schedulePriorityFilterSync();
    }

    private void clearUidCaches() {
        mUidHideCache.clear();
        mUnscopedUidCache.clear();
    }

    private void notifyAccessibilitySpoofChanged(@NonNull Set<String> packages) {
        if (packages.isEmpty()) return;
        AccessibilityManagerInternal ami =
                LocalServices.getService(AccessibilityManagerInternal.class);
        if (ami == null) return;
        int[] users = getUserIds();
        for (String pkg : packages) {
            for (int userId : users) {
                try {
                    ami.onAccessibilitySettingsSpoofChanged(pkg, userId);
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private void recordFilter(@Nullable String caller, int amount, @NonNull FilterType type) {
        if (caller == null || amount <= 0) return;
        int total = mFilterStats.increment(caller, amount, type);
        if (total % 100 == 0) {
            mBgHandler.post(() -> mStorage.writeStatsJson(mFilterStats.toJsonString()));
        }
    }

    private void recordFilterForUid(int callingUid, int amount, @NonNull FilterType type) {
        UidHideEntry entry = mUidHideCache.get(callingUid);
        if (entry != null) {
            recordFilter(entry.callerPkg, amount, type);
        }
    }

    // =========================================================================
    // Core Policy Evaluation (Exact HMA-OSS v95 Semantics)
    // =========================================================================

    public boolean isActive() {
        return mMasterEnabled && !mSnapshot.scopedCallers.isEmpty();
    }

    public boolean isMasterEnabled() {
        return mMasterEnabled;
    }

    public boolean isCallerScoped(@Nullable String caller) {
        return mMasterEnabled && caller != null && mSnapshot.scopedCallers.contains(caller);
    }

    public boolean isSystemPackage(@Nullable String packageName) {
        return packageName != null && mSnapshot.systemApps.contains(packageName);
    }

    /**
     * True when the caller is explicitly marked unrestricted (and not scoped in HMA), allowing it
     * to bypass built-in ROM/root package hiding in {@link AppsFilterBase} while still remaining
     * hidden as a target from other scoped apps.
     */
    public boolean isUnrestrictedCaller(@Nullable Object callingSetting) {
        if (!mMasterEnabled || callingSetting == null) return false;
        PolicySnapshot snap = mSnapshot;
        if (snap.unrestrictedCallers.isEmpty()) return false;
        if (callingSetting instanceof PackageStateInternal) {
            String pkg = ((PackageStateInternal) callingSetting).getPackageName();
            return snap.unrestrictedCallers.contains(pkg) && !snap.scopedCallers.contains(pkg);
        }
        if (callingSetting instanceof SharedUserApi) {
            ArraySet<? extends PackageStateInternal> pkgs =
                    ((SharedUserApi) callingSetting).getPackageStates();
            for (int i = pkgs.size() - 1; i >= 0; i--) {
                String pkg = pkgs.valueAt(i).getPackageName();
                if (snap.unrestrictedCallers.contains(pkg) && !snap.scopedCallers.contains(pkg)) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isAppInGmsIgnoredPackages(@NonNull String caller, @NonNull String query) {
        return AppHideConstants.GMS_PACKAGES.contains(caller)
                && mPresetEngine.appHasGmsConnection(query);
    }

    public boolean shouldHide(@Nullable String caller, @Nullable String query) {
        if (!mMasterEnabled || caller == null || query == null) return false;
        if (caller.equals(query)) return false;
        if (AppHideConstants.PACKAGES_SHOULD_NOT_HIDE.contains(caller)
                || AppHideConstants.PACKAGES_SHOULD_NOT_HIDE.contains(query)) {
            return false;
        }
        PolicySnapshot snap = mSnapshot;
        AppConfig appConfig = snap.config.scope.get(caller);
        if (appConfig == null) return false;
        return shouldHideInt(caller, query, appConfig, snap);
    }

    private boolean shouldHideInt(@NonNull String caller, @NonNull String query,
            @NonNull AppConfig appConfig, @NonNull PolicySnapshot snap) {
        if (isVisibleDefaultImeForCaller(caller, query, appConfig, snap)) {
            return false;
        }
        // Play services modules are GMS code and get GMS's own visibility. As non-system
        // packages, whitelist mode would otherwise hide them, and the caller's GMS client
        // libraries (Cast, Maps, ...) retry the module load in a tight loop.
        if (AppHideConstants.isGmsModule(query)) {
            if (AppHideConstants.GMS_PACKAGES.contains(caller)) return false;
            query = AppHideConstants.GMS_PACKAGE_NAME;
        }
        if (appConfig.extraAppList.contains(query)) {
            return !appConfig.useWhitelist;
        }
        if (appConfig.extraOppositeAppList.contains(query)) {
            return appConfig.useWhitelist;
        }

        if (!appConfig.applyTemplates.isEmpty()) {
            for (String tplName : appConfig.applyTemplates) {
                Template tpl = snap.config.templates.get(tplName);
                if (tpl != null && tpl.appList.contains(query)) {
                    return !isAppInGmsIgnoredPackages(caller, query) && !appConfig.useWhitelist;
                }
            }
        }

        if (!appConfig.applyPresets.isEmpty()
                && !snap.config.ignoredPackagesForPresets.contains(query)) {
            for (String presetName : appConfig.applyPresets) {
                if (mPresetEngine.containsPackage(presetName, query)) {
                    String overriddenCaller = AppHideConstants.VENDING_PACKAGE_NAME.equals(caller)
                            ? AppHideConstants.GMS_PACKAGE_NAME
                            : caller;
                    return !isAppInGmsIgnoredPackages(overriddenCaller, query);
                }
            }
        }

        if (appConfig.useWhitelist && appConfig.excludeSystemApps
                && snap.systemApps.contains(query)) {
            return false;
        }

        return appConfig.useWhitelist;
    }

    /**
     * Fast path for {@link com.android.server.pm.AppsFilterBase#shouldFilterApplication}.
     * Reads caller package names directly from {@code callingSetting} (zero PM locks).
     */
    public boolean shouldHideForAppsFilter(@NonNull Computer computer, int callingUid,
            @Nullable Object callingSetting, @Nullable String targetPackage) {
        if (!isActive() || targetPackage == null) return false;
        if (UserHandle.getAppId(callingUid) < Process.FIRST_APPLICATION_UID) return false;
        if (mUnscopedUidCache.contains(callingUid)) return false;

        UidHideEntry cached = mUidHideCache.get(callingUid);
        if (cached != null && cached.hiddenTargets.contains(targetPackage)) {
            recordFilter(cached.callerPkg, 1, FilterType.PACKAGE_MANAGER);
            return true;
        }

        if (AppHideConstants.PACKAGES_SHOULD_NOT_HIDE.contains(targetPackage)) return false;

        PolicySnapshot snap = mSnapshot;
        boolean anyScoped = false;
        if (callingSetting instanceof PackageStateInternal) {
            String caller = ((PackageStateInternal) callingSetting).getPackageName();
            AppConfig cfg = snap.config.scope.get(caller);
            if (cfg != null) {
                anyScoped = true;
                if (!caller.equals(targetPackage)
                        && !AppHideConstants.PACKAGES_SHOULD_NOT_HIDE.contains(caller)
                        && shouldHideInt(caller, targetPackage, cfg, snap)) {
                    putUidHideCache(callingUid, caller, targetPackage);
                    recordFilter(caller, 1, FilterType.PACKAGE_MANAGER);
                    return true;
                }
            }
        } else if (callingSetting instanceof SharedUserApi) {
            ArraySet<? extends PackageStateInternal> pkgs =
                    ((SharedUserApi) callingSetting).getPackageStates();
            for (int i = pkgs.size() - 1; i >= 0; i--) {
                String caller = pkgs.valueAt(i).getPackageName();
                AppConfig cfg = snap.config.scope.get(caller);
                if (cfg != null) {
                    anyScoped = true;
                    if (!caller.equals(targetPackage)
                            && !AppHideConstants.PACKAGES_SHOULD_NOT_HIDE.contains(caller)
                            && shouldHideInt(caller, targetPackage, cfg, snap)) {
                        putUidHideCache(callingUid, caller, targetPackage);
                        recordFilter(caller, 1, FilterType.PACKAGE_MANAGER);
                        return true;
                    }
                }
            }
        } else {
            return shouldHideFromUid(computer, callingUid, targetPackage);
        }

        if (!anyScoped) {
            mUnscopedUidCache.add(callingUid);
        }
        return false;
    }

    /**
     * Checks whether {@code targetPackage} should be hidden from {@code callingUid}
     * using an already-acquired {@link Computer} snapshot.
     */
    public boolean shouldHideFromUid(@Nullable Computer computer, int callingUid,
            @Nullable String targetPackage) {
        if (!isActive() || targetPackage == null) return false;
        if (UserHandle.getAppId(callingUid) < Process.FIRST_APPLICATION_UID) return false;
        if (mUnscopedUidCache.contains(callingUid)) return false;

        UidHideEntry cached = mUidHideCache.get(callingUid);
        if (cached != null && cached.hiddenTargets.contains(targetPackage)) {
            recordFilter(cached.callerPkg, 1, FilterType.PACKAGE_MANAGER);
            return true;
        }

        Computer comp = computer != null ? computer : getComputerSnapshot();
        if (comp == null) return false;

        Pair<PackageStateInternal, SharedUserApi> pair =
                comp.getPackageOrSharedUser(UserHandle.getAppId(callingUid));
        if (pair == null) return false;
        Object callingSetting = pair.first != null ? pair.first : pair.second;
        if (callingSetting == null) return false;
        return shouldHideForAppsFilter(comp, callingUid, callingSetting, targetPackage);
    }

    /**
     * Checks whether {@code callingUid} should see {@code PERMISSION_DENIED} when probing
     * {@code targetUid}'s permissions over a remote Binder transaction.
     */
    public boolean shouldHideUidPermissions(@Nullable PackageDataSnapshot snapshot,
            int callingUid, int targetUid) {
        if (!isActive() || callingUid == targetUid) return false;
        final int callingAppId = UserHandle.getAppId(callingUid);
        final int targetAppId = UserHandle.getAppId(targetUid);
        if (callingAppId < Process.FIRST_APPLICATION_UID
                || targetAppId < Process.FIRST_APPLICATION_UID) {
            return false;
        }
        if (mUnscopedUidCache.contains(callingUid)) return false;

        Computer comp = (snapshot instanceof Computer)
                ? (Computer) snapshot : getComputerSnapshot();
        if (comp == null) return false;

        Pair<PackageStateInternal, SharedUserApi> targetPair =
                comp.getPackageOrSharedUser(targetAppId);
        if (targetPair == null) return false;

        if (targetPair.first != null) {
            return shouldHideFromUid(comp, callingUid, targetPair.first.getPackageName());
        }
        if (targetPair.second != null) {
            ArraySet<? extends PackageStateInternal> pkgs = targetPair.second.getPackageStates();
            if (pkgs.isEmpty()) return false;
            // Hide UID permissions if ALL packages in the shared UID are hidden from caller
            for (int i = pkgs.size() - 1; i >= 0; i--) {
                if (!shouldHideFromUid(comp, callingUid, pkgs.valueAt(i).getPackageName())) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private void putUidHideCache(int callingUid, @NonNull String caller, @NonNull String target) {
        mUnscopedUidCache.remove(callingUid);
        UidHideEntry entry = mUidHideCache.computeIfAbsent(
                callingUid, k -> new UidHideEntry(caller));
        entry.hiddenTargets.add(target);
    }

    // =========================================================================
    // Activity Launch & Broadcast Protection
    // =========================================================================

    public boolean shouldHideActivityLaunch(@Nullable String caller, @Nullable String target) {
        if (!isActive() || caller == null || target == null) return false;
        if (caller.equals(target)) return false;
        if (AppHideConstants.PACKAGES_SHOULD_NOT_HIDE.contains(caller)
                || AppHideConstants.PACKAGES_SHOULD_NOT_HIDE.contains(target)) {
            return false;
        }
        PolicySnapshot snap = mSnapshot;
        AppConfig appConfig = snap.config.scope.get(caller);
        if (appConfig == null) return false;

        boolean protectionOn = appConfig.invertActivityLaunchProtection
                ? snap.config.disableActivityLaunchProtection
                : !snap.config.disableActivityLaunchProtection;
        if (!protectionOn) return false;

        boolean hidden = shouldHideInt(caller, target, appConfig, snap);
        if (hidden) {
            recordFilter(caller, 1, FilterType.ACTIVITY_LAUNCH);
        }
        return hidden;
    }

    public boolean shouldHideActivityLaunchFromUid(@Nullable Computer computer,
            int callingUid, @Nullable String target) {
        if (!isActive() || target == null) return false;
        if (UserHandle.getAppId(callingUid) < Process.FIRST_APPLICATION_UID) return false;
        if (mUnscopedUidCache.contains(callingUid)) return false;

        String[] callers = getPackagesForUid(computer, callingUid);
        if (callers == null) return false;
        for (String caller : callers) {
            if (shouldHideActivityLaunch(caller, target)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether {@code USB_FUNCTION_ADB} should be stripped from {@code ACTION_USB_STATE}
     * broadcasts delivered to {@code receiverPackage} (per-receiver refinement over HMA-OSS
     * global mutation so SystemUI/Settings keep real USB debugging state).
     */
    public boolean shouldStripUsbAdbForPackage(@Nullable String receiverPackage) {
        if (!isActive() || receiverPackage == null) return false;
        PolicySnapshot snap = mSnapshot;
        if (snap.config.disableActivityLaunchProtection) return false;
        AppConfig cfg = snap.config.scope.get(receiverPackage);
        if (cfg == null) return false;
        // Strip for any scoped app with dev_options preset or explicit adb_enabled spoof
        if (cfg.applySettingsPresets.contains(AppHideSettingsPresets.PRESET_DEV_OPTIONS)) {
            return true;
        }
        String[] out = new String[1];
        return resolveSpoofedSetting(receiverPackage, Settings.Global.ADB_ENABLED,
                AppHideConstants.SETTINGS_GLOBAL, cfg, snap, out);
    }

    public boolean shouldStripUsbAdbForUid(int receiverUid) {
        if (!isActive()) return false;
        if (UserHandle.getAppId(receiverUid) < Process.FIRST_APPLICATION_UID) return false;
        if (mUnscopedUidCache.contains(receiverUid)) return false;
        String[] pkgs = getPackagesForUid(null, receiverUid);
        if (pkgs == null) return false;
        for (String pkg : pkgs) {
            if (shouldStripUsbAdbForPackage(pkg)) return true;
        }
        return false;
    }

    // =========================================================================
    // Installation Source Spoofing
    // =========================================================================

    public int shouldHideInstallationSource(@Nullable Computer computer, int callingUid,
            @Nullable String targetPackage, int callingUserId) {
        if (!isActive() || targetPackage == null) {
            return AppHideConstants.FAKE_INSTALL_SOURCE_DISABLED;
        }
        if (UserHandle.getAppId(callingUid) < Process.FIRST_APPLICATION_UID) {
            return AppHideConstants.FAKE_INSTALL_SOURCE_DISABLED;
        }
        if (mUnscopedUidCache.contains(callingUid)) {
            return AppHideConstants.FAKE_INSTALL_SOURCE_DISABLED;
        }

        String[] callingApps = getPackagesForUid(computer, callingUid);
        if (callingApps == null || callingApps.length == 0) {
            return AppHideConstants.FAKE_INSTALL_SOURCE_DISABLED;
        }

        PolicySnapshot snap = mSnapshot;
        for (String caller : callingApps) {
            AppConfig appConfig = snap.config.scope.get(caller);
            if (appConfig == null || !appConfig.hideInstallationSource) continue;
            if (caller.equals(targetPackage) && appConfig.excludeTargetInstallationSource) {
                continue;
            }
            // Verify target package actually exists for callingUser (matching HMA-OSS)
            PackageManagerInternal pmi = getPmInternal();
            if (pmi != null && pmi.getPackageUid(targetPackage, 0L, callingUserId) < 0) {
                return AppHideConstants.FAKE_INSTALL_SOURCE_DISABLED;
            }
            // Never spoof installer metadata for a package hidden from this caller
            if (!caller.equals(targetPackage)
                    && !AppHideConstants.PACKAGES_SHOULD_NOT_HIDE.contains(targetPackage)
                    && shouldHideInt(caller, targetPackage, appConfig, snap)) {
                return AppHideConstants.FAKE_INSTALL_SOURCE_DISABLED;
            }
            Computer comp = computer != null ? computer : getComputerSnapshot();
            if (comp != null && AppsFilterBase.shouldHideFromUid(comp, callingUid, targetPackage)) {
                return AppHideConstants.FAKE_INSTALL_SOURCE_DISABLED;
            }
            int result;
            if (snap.systemApps.contains(targetPackage)) {
                result = appConfig.hideSystemInstallationSource
                        ? AppHideConstants.FAKE_INSTALL_SOURCE_SYSTEM
                        : AppHideConstants.FAKE_INSTALL_SOURCE_DISABLED;
            } else {
                result = AppHideConstants.FAKE_INSTALL_SOURCE_USER;
            }
            if (result != AppHideConstants.FAKE_INSTALL_SOURCE_DISABLED) {
                recordFilter(caller, 1, FilterType.INSTALLER);
                return result;
            }
        }
        return AppHideConstants.FAKE_INSTALL_SOURCE_DISABLED;
    }

    @NonNull
    public InstallSourceInfo getFakeUserInstallSourceInfo() {
        ensureVendingInfo();
        return new InstallSourceInfo(
                AppHideConstants.VENDING_PACKAGE_NAME,
                mVendingSigningInfo,
                AppHideConstants.VENDING_PACKAGE_NAME,
                AppHideConstants.VENDING_PACKAGE_NAME,
                AppHideConstants.VENDING_PACKAGE_NAME,
                PackageInstaller.PACKAGE_SOURCE_STORE);
    }

    @NonNull
    public InstallSourceInfo getFakeSystemInstallSourceInfo() {
        return mFakeSystemInstallSource;
    }

    public boolean isVendingUid(int uid) {
        ensureVendingInfo();
        return mVendingAppId >= Process.FIRST_APPLICATION_UID
                && UserHandle.getAppId(uid) == mVendingAppId;
    }

    private void ensureVendingInfo() {
        if (!mVendingInfoAttempted) {
            refreshVendingInfo();
        }
    }

    private void refreshVendingInfo() {
        PackageManagerInternal pmi = getPmInternal();
        if (pmi == null) return;
        mVendingInfoAttempted = true;
        try {
            PackageInfo pi = pmi.getPackageInfo(
                    AppHideConstants.VENDING_PACKAGE_NAME,
                    PackageManager.GET_SIGNING_CERTIFICATES,
                    Process.SYSTEM_UID,
                    UserHandle.USER_SYSTEM);
            if (pi != null) {
                mVendingSigningInfo = pi.signingInfo;
                if (pi.applicationInfo != null) {
                    mVendingAppId = UserHandle.getAppId(pi.applicationInfo.uid);
                }
            }
        } catch (Throwable t) {
            Slog.w(TAG, "Failed fetching Play Store signing info", t);
        }
    }

    // =========================================================================
    // Settings Spoofing (SettingsSpoofBridge.Provider)
    // =========================================================================

    @Override
    public boolean hasSettingsSpoof(@NonNull String callerPackage) {
        return mMasterEnabled && mSnapshot.settingsSpoofedCallers.contains(callerPackage);
    }

    @Override
    public boolean getSpoofedSetting(@NonNull String callerPackage, @NonNull String name,
            @NonNull String database, @NonNull String[] outValue) {
        if (!mMasterEnabled) return false;
        PolicySnapshot snap = mSnapshot;
        AppConfig appConfig = snap.config.scope.get(callerPackage);
        if (appConfig == null || !appConfig.hasAnySettingsReplacement()) return false;

        boolean matched = resolveSpoofedSetting(callerPackage, name, database,
                appConfig, snap, outValue);
        if (matched) {
            recordFilter(callerPackage, 1, FilterType.SETTINGS);
        }
        return matched;
    }

    private boolean resolveSpoofedSetting(@NonNull String callerPackage, @NonNull String name,
            @NonNull String database, @NonNull AppConfig appConfig,
            @NonNull PolicySnapshot snap, @NonNull String[] outValue) {
        final String canonicalQueryDb = SettingsSpoofBridge.canonicalizeDatabase(database, name);

        // 1. Per-app extraSettings (highest precedence)
        List<ReplacementItem> extras = appConfig.extraSettings.settingsList;
        for (int i = 0; i < extras.size(); i++) {
            ReplacementItem item = extras.get(i);
            if (matchesSettingItem(item, name, database, canonicalQueryDb)) {
                outValue[0] = item.value;
                return true;
            }
        }

        // 2. Applied settingsTemplates
        if (!appConfig.applySettingTemplates.isEmpty()) {
            for (String tplName : appConfig.applySettingTemplates) {
                SettingsTemplate tpl = snap.config.settingsTemplates.get(tplName);
                if (tpl == null) continue;
                List<ReplacementItem> items = tpl.settingsList;
                for (int i = 0; i < items.size(); i++) {
                    ReplacementItem item = items.get(i);
                    if (matchesSettingItem(item, name, database, canonicalQueryDb)) {
                        outValue[0] = item.value;
                        return true;
                    }
                }
            }
        }

        // 3. Applied built-in settingsPresets
        if (!appConfig.applySettingsPresets.isEmpty()) {
            for (String presetName : appConfig.applySettingsPresets) {
                ReplacementItem item = AppHideSettingsPresets.findReplacement(
                        presetName, name, canonicalQueryDb);
                if (item != null) {
                    outValue[0] = item.value;
                    return true;
                }
            }
        }

        return false;
    }

    private static boolean matchesSettingItem(@NonNull ReplacementItem item,
            @NonNull String queryName, @NonNull String rawQueryDb,
            @NonNull String canonicalQueryDb) {
        if (!item.name.equals(queryName)) return false;
        if (item.database.equals(rawQueryDb)) return true;
        String canonicalItemDb = SettingsSpoofBridge.canonicalizeDatabase(item.database, item.name);
        return canonicalItemDb.equals(canonicalQueryDb);
    }

    // =========================================================================
    // Accessibility & Input Method Spoofing
    // =========================================================================

    public boolean isAccessibilitySpoofed(int callingUid) {
        if (!mMasterEnabled || mSnapshot.a11ySpoofedCallers.isEmpty()) return false;
        if (UserHandle.getAppId(callingUid) < Process.FIRST_APPLICATION_UID) return false;
        String[] pkgs = getPackagesForUid(null, callingUid);
        if (pkgs == null) return false;
        Set<String> a11ySet = mSnapshot.a11ySpoofedCallers;
        for (String pkg : pkgs) {
            if (a11ySet.contains(pkg)) return true;
        }
        return false;
    }

    @Nullable
    public String getInputMethodSpoofedCaller(int callingUid) {
        if (!mMasterEnabled || mSnapshot.imeSpoofedCallers.isEmpty()) return null;
        if (UserHandle.getAppId(callingUid) < Process.FIRST_APPLICATION_UID) return null;
        String[] pkgs = getPackagesForUid(null, callingUid);
        if (pkgs == null) return null;
        Set<String> imeSet = mSnapshot.imeSpoofedCallers;
        for (String pkg : pkgs) {
            if (imeSet.contains(pkg)) return pkg;
        }
        return null;
    }

    @NonNull
    public ComponentName getFakeInputMethodComponent(@NonNull String caller) {
        String[] out = new String[1];
        PolicySnapshot snap = mSnapshot;
        AppConfig cfg = snap.config.scope.get(caller);
        if (cfg != null && resolveSpoofedSetting(caller, Settings.Secure.DEFAULT_INPUT_METHOD,
                AppHideConstants.SETTINGS_SECURE, cfg, snap, out) && out[0] != null) {
            ComponentName cn = ComponentName.unflattenFromString(out[0]);
            if (cn != null) return cn;
        }
        return new ComponentName(
                AppHideConstants.GBOARD_PACKAGE_NAME,
                AppHideConstants.GBOARD_CLASS_NAME);
    }

    public void recordSettingsFilter(@Nullable String caller) {
        recordFilter(caller, 1, FilterType.SETTINGS);
    }

    public void recordPmFilter(@Nullable String caller, int count) {
        recordFilter(caller, count, FilterType.PACKAGE_MANAGER);
    }

    // =========================================================================
    // Process / Zygote / Data Isolation / Vold / AppZygote
    // =========================================================================

    public boolean shouldForceMountData(@Nullable String packageName, int targetSdkVersion,
            boolean isTopApp) {
        if (!mMasterEnabled || packageName == null) return false;
        PolicySnapshot snap = mSnapshot;
        if (!snap.config.forceMountData) return false;
        if (!snap.scopedCallers.contains(packageName)) return false;
        if (snap.systemApps.contains(packageName)) return false;
        if (targetSdkVersion >= Build.VERSION_CODES.R || !isTopApp) return false;
        boolean appDataIsoActive = snap.config.altAppDataIsolation
                || SystemProperties.getBoolean(PROP_APP_DATA_ISOLATION, true);
        return appDataIsoActive;
    }

    public boolean shouldForceAltAppDataIsolation() {
        return mMasterEnabled && mSnapshot.config.altAppDataIsolation;
    }

    public boolean shouldForceAltVoldAppDataIsolation() {
        return mMasterEnabled
                && mSnapshot.config.altVoldAppDataIsolation
                && SystemProperties.getBoolean(PROP_FUSE_ENABLED, false);
    }

    public boolean shouldSkipSystemAppDataIsolation() {
        return mMasterEnabled && mSnapshot.config.skipSystemAppDataIsolation;
    }

    public boolean isVoldIsolationExcluded(@Nullable String packageName) {
        if (!mMasterEnabled || packageName == null) return false;
        AppConfig cfg = mSnapshot.config.scope.get(packageName);
        return cfg != null && cfg.excludeVoldIsolation;
    }

    /**
     * Returns restricted GIDs to remove from {@code packageName}'s process GIDs, or {@code null}.
     */
    @Nullable
    public int[] getRestrictedZygoteGids(@Nullable String packageName) {
        if (!mMasterEnabled || packageName == null) return null;
        AppConfig cfg = mSnapshot.config.scope.get(packageName);
        if (cfg == null || cfg.restrictedZygotePermissions.isEmpty()) return null;

        List<Integer> raw = cfg.restrictedZygotePermissions;
        int count = 0;
        for (int i = 0; i < raw.size(); i++) {
            if (AppHideConstants.ALLOWED_RESTRICTED_GIDS.contains(raw.get(i))) {
                count++;
            }
        }
        if (count == 0) return null;
        int[] result = new int[count];
        int idx = 0;
        for (int i = 0; i < raw.size(); i++) {
            int gid = raw.get(i);
            if (AppHideConstants.ALLOWED_RESTRICTED_GIDS.contains(gid)) {
                result[idx++] = gid;
            }
        }
        recordFilter(packageName, 1, FilterType.OTHERS);
        return result;
    }

    /**
     * True when {@code packageName} has {@code APP_ZYGOTE_GID (3009)} in
     * {@code restrictedZygotePermissions}, instructing {@code ServiceRecord} to promote
     * non-native {@code FLAG_ISOLATED_PROCESS} services to {@code FLAG_USE_APP_ZYGOTE}.
     */
    public boolean shouldUseAppZygoteForIsolatedService(@Nullable String packageName) {
        if (!mMasterEnabled || packageName == null) return false;
        AppConfig cfg = mSnapshot.config.scope.get(packageName);
        return cfg != null
                && cfg.restrictedZygotePermissions.contains(AppHideConstants.APP_ZYGOTE_GID);
    }

    // =========================================================================
    // Privileged Management IPC (invoked via ActivityManagerService)
    // =========================================================================

    @NonNull
    public ParcelFileDescriptor readConfigFd() throws IOException {
        final String json;
        synchronized (mConfigLock) {
            try {
                json = mSnapshot.config.toJsonString();
            } catch (JSONException e) {
                throw new IOException("Failed serializing AppHide config", e);
            }
        }
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
        final ParcelFileDescriptor writeEnd = pipe[1];
        mBgHandler.post(() -> {
            try (OutputStream os = new ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)) {
                os.write(json.getBytes(StandardCharsets.UTF_8));
                os.flush();
            } catch (IOException e) {
                Slog.w(TAG, "Error streaming AppHide config to pipe", e);
            }
        });
        return pipe[0];
    }

    public boolean writeConfigFd(@NonNull ParcelFileDescriptor fd) {
        String json;
        try (InputStream is = new ParcelFileDescriptor.AutoCloseInputStream(fd)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
            byte[] buf = new byte[8192];
            int total = 0;
            int n;
            while ((n = is.read(buf)) >= 0) {
                total += n;
                if (total > MAX_CONFIG_BYTES) {
                    Slog.e(TAG, "Config exceeds max allowed size (" + MAX_CONFIG_BYTES + ")");
                    return false;
                }
                bos.write(buf, 0, n);
            }
            json = bos.toString(StandardCharsets.UTF_8.name());
        } catch (IOException e) {
            Slog.e(TAG, "Failed reading config from PFD", e);
            return false;
        }

        final AppHideConfig parsed;
        try {
            parsed = AppHideConfig.parse(json);
        } catch (JSONException e) {
            Slog.e(TAG, "Invalid AppHide config JSON", e);
            return false;
        }

        synchronized (mConfigLock) {
            return saveConfigLocked(parsed);
        }
    }

    @NonNull
    public String getFilterStatsJson() {
        return mFilterStats.toJsonString();
    }

    public void clearFilterStats() {
        mFilterStats.clear();
        mBgHandler.post(() -> mStorage.writeStatsJson(mFilterStats.toJsonString()));
    }

    @NonNull
    public List<String> getPresetPackages(@NonNull String presetName) {
        return mPresetEngine.getPackagesForPreset(presetName);
    }

    public void reloadPresetsFromScratch() {
        mBgHandler.post(() -> reloadPresetsInternal(true));
    }

    @NonNull
    public Bundle getStatusBundle() {
        PolicySnapshot snap = mSnapshot;
        Bundle b = new Bundle();
        b.putBoolean("enabled", mMasterEnabled);
        b.putInt("configVersion", snap.config.configVersion);
        b.putInt("scopedCount", snap.scopedCallers.size());
        b.putInt("templateCount", snap.config.templates.size());
        b.putInt("settingsTemplateCount", snap.config.settingsTemplates.size());
        b.putInt("totalFilterCount", mFilterStats.getTotalCount());
        b.putBoolean("appDataIsolationProp",
                SystemProperties.getBoolean(PROP_APP_DATA_ISOLATION, true));
        b.putBoolean("voldAppDataIsolationProp",
                SystemProperties.getBoolean(PROP_VOLD_APP_DATA_ISOLATION, false));
        b.putBoolean("fuseEnabled", SystemProperties.getBoolean(PROP_FUSE_ENABLED, false));
        return b;
    }


    // =========================================================================
    // Kernel SUSFS Per-Caller getpriority / ioprio_get Filter Sync
    // =========================================================================

    private void schedulePriorityFilterSync() {
        mBgHandler.removeCallbacks(mPriorityFilterSyncRunnable);
        mBgHandler.postDelayed(mPriorityFilterSyncRunnable, 50L);
    }

    private void syncKernelPriorityFilter() {
        final String content = buildPriorityFilterPayload();
        synchronized (mPrioritySyncLock) {
            if (content.equals(mLastWrittenPriorityFilter)) {
                return;
            }
            if (mStorage.writePriorityFilter(content)) {
                mLastWrittenPriorityFilter = content;
            }
        }
    }

    @NonNull
    private String buildPriorityFilterPayload() {
        if (!mMasterEnabled) {
            return "";
        }
        final PolicySnapshot snap = mSnapshot;
        if (snap.scopedCallers.isEmpty() && snap.unrestrictedCallers.isEmpty()) {
            return "";
        }
        final PackageManagerInternal pmi = getPmInternal();
        if (pmi == null) {
            return "";
        }

        final TreeMap<Integer, Set<String>> appIdToPackages = new TreeMap<>();
        final int[] userIds = getUserIds();
        for (int userId : userIds) {
            List<ApplicationInfo> apps = pmi.getInstalledApplications(
                    0L, userId, Process.SYSTEM_UID);
            if (apps == null) continue;
            for (int i = 0; i < apps.size(); i++) {
                ApplicationInfo ai = apps.get(i);
                if (ai == null || ai.packageName == null) continue;
                int appId = UserHandle.getAppId(ai.uid);
                if (appId < Process.FIRST_APPLICATION_UID
                        || appId > Process.LAST_APPLICATION_UID) {
                    continue;
                }
                appIdToPackages.computeIfAbsent(appId, k -> new HashSet<>()).add(ai.packageName);
            }
        }
        if (appIdToPackages.isEmpty()) {
            return "";
        }

        final TreeSet<Integer> unrestrictedAppIds = new TreeSet<>();
        final TreeMap<Integer, List<String>> scopedCallersByAppId = new TreeMap<>();
        for (Map.Entry<Integer, Set<String>> e : appIdToPackages.entrySet()) {
            int appId = e.getKey();
            List<String> scopedPkgs = null;
            boolean anyUnrestricted = false;
            for (String pkg : e.getValue()) {
                if (AppHideConstants.PACKAGES_SHOULD_NOT_HIDE.contains(pkg)) continue;
                if (snap.scopedCallers.contains(pkg)) {
                    if (scopedPkgs == null) scopedPkgs = new ArrayList<>(1);
                    scopedPkgs.add(pkg);
                } else if (snap.unrestrictedCallers.contains(pkg)) {
                    anyUnrestricted = true;
                }
            }
            if (scopedPkgs != null) {
                scopedCallersByAppId.put(appId, scopedPkgs);
            } else if (anyUnrestricted) {
                unrestrictedAppIds.add(appId);
            }
        }

        final StringBuilder sb = new StringBuilder(1024);
        for (Integer appId : unrestrictedAppIds) {
            sb.append('!').append(appId).append('\n');
        }

        for (Map.Entry<Integer, List<String>> callerEntry : scopedCallersByAppId.entrySet()) {
            final int callerAppId = callerEntry.getKey();
            final List<String> callerPkgs = callerEntry.getValue();
            boolean wroteCallerHeader = false;

            for (Map.Entry<Integer, Set<String>> targetEntry : appIdToPackages.entrySet()) {
                final int targetAppId = targetEntry.getKey();
                if (targetAppId == callerAppId) continue;

                final Set<String> targetPkgs = targetEntry.getValue();
                if (targetPkgs.isEmpty()) continue;

                // Mirror shouldHideUidPermissions / getPackagesForUid: hide targetAppId from
                // callerAppId iff EVERY package sharing targetAppId is hidden from callerAppId.
                boolean allTargetsHidden = true;
                for (String targetPkg : targetPkgs) {
                    boolean hiddenFromAnyCallerPkg = false;
                    for (int i = 0; i < callerPkgs.size(); i++) {
                        String callerPkg = callerPkgs.get(i);
                        AppConfig cfg = snap.config.scope.get(callerPkg);
                        if (cfg != null
                                && !callerPkg.equals(targetPkg)
                                && !AppHideConstants.PACKAGES_SHOULD_NOT_HIDE.contains(targetPkg)
                                && shouldHideInt(callerPkg, targetPkg, cfg, snap)) {
                            hiddenFromAnyCallerPkg = true;
                            break;
                        }
                    }
                    if (!hiddenFromAnyCallerPkg) {
                        allTargetsHidden = false;
                        break;
                    }
                }

                if (allTargetsHidden) {
                    if (!wroteCallerHeader) {
                        sb.append(callerAppId).append(':');
                        wroteCallerHeader = true;
                    } else {
                        sb.append(',');
                    }
                    sb.append(targetAppId);
                }
            }

            if (wroteCallerHeader) {
                sb.append('\n');
            }
        }
        return sb.toString();
    }
    // =========================================================================
    // Internal Helpers
    // =========================================================================

    @Nullable
    private PackageManagerInternal getPmInternal() {
        PackageManagerInternal pmi = mPmInternal;
        if (pmi == null) {
            pmi = LocalServices.getService(PackageManagerInternal.class);
            mPmInternal = pmi;
        }
        return pmi;
    }

    @Nullable
    private Computer getComputerSnapshot() {
        PackageManagerInternal pmi = getPmInternal();
        if (pmi == null) return null;
        PackageDataSnapshot snap = pmi.snapshot();
        return (snap instanceof Computer) ? (Computer) snap : null;
    }

    @Nullable
    private String[] getPackagesForUid(@Nullable Computer computer, int uid) {
        Computer comp = computer != null ? computer : getComputerSnapshot();
        if (comp == null) return null;
        Pair<PackageStateInternal, SharedUserApi> pair =
                comp.getPackageOrSharedUser(UserHandle.getAppId(uid));
        if (pair == null) return null;
        if (pair.first != null) {
            return new String[] { pair.first.getPackageName() };
        }
        if (pair.second != null) {
            ArraySet<? extends PackageStateInternal> pkgs = pair.second.getPackageStates();
            int size = pkgs.size();
            if (size == 0) return null;
            String[] result = new String[size];
            for (int i = 0; i < size; i++) {
                result[i] = pkgs.valueAt(i).getPackageName();
            }
            return result;
        }
        return null;
    }

    @NonNull
    private int[] getUserIds() {
        UserManagerInternal umi = mUmInternal;
        if (umi == null) {
            umi = LocalServices.getService(UserManagerInternal.class);
            mUmInternal = umi;
        }
        if (umi != null) {
            int[] ids = umi.getUserIds();
            if (ids != null && ids.length > 0) return ids;
        }
        return new int[] { UserHandle.USER_SYSTEM };
    }

    private static boolean isSystemApp(@NonNull ApplicationInfo ai) {
        return (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                || (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
    }
}
