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
import android.content.pm.ApplicationInfo;
import android.util.Slog;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Dynamic APK-scanning app preset engine + GMS/Firebase connection detector.
 * Implements all 7 HMA-OSS v95 presets ({@code custom_rom}, {@code detector_apps},
 * {@code root_apps}, {@code xposed}, {@code sus_apps}, {@code shizuku_dhizuku},
 * {@code accessibility_apps}) plus {@code RiskyPackageUtils} GMS auto-protection.
 */
public final class AppHidePresetEngine {
    private static final String TAG = "AppHidePresetEngine";

    public static final String PRESET_CUSTOM_ROM = "custom_rom";
    public static final String PRESET_DETECTOR_APPS = "detector_apps";
    public static final String PRESET_ROOT_APPS = "root_apps";
    public static final String PRESET_XPOSED = "xposed";
    public static final String PRESET_SUS_APPS = "sus_apps";
    public static final String PRESET_SHIZUKU_DHIZUKU = "shizuku_dhizuku";
    public static final String PRESET_ACCESSIBILITY_APPS = "accessibility_apps";

    private static final Set<String> ALL_PRESET_NAMES = Set.of(
            PRESET_CUSTOM_ROM,
            PRESET_DETECTOR_APPS,
            PRESET_ROOT_APPS,
            PRESET_XPOSED,
            PRESET_SUS_APPS,
            PRESET_SHIZUKU_DHIZUKU,
            PRESET_ACCESSIBILITY_APPS
    );

    // Binary AndroidManifest.xml UTF-16LE needle sequences (matching HMA-OSS)
    private static final byte[] NEEDLE_GMS_PROP = toUtf16Le("com.google.android.gms.");
    private static final byte[] NEEDLE_FIREBASE_PROP = toUtf16Le("com.google.android.firebase.");
    private static final byte[] NEEDLE_ACCESS_SUPERUSER =
            toUtf16Le("android.permission.ACCESS_SUPERUSER");
    private static final byte[] NEEDLE_BIND_ACCESSIBILITY =
            toUtf16Le("android.permission.BIND_ACCESSIBILITY_SERVICE");
    private static final byte[] NEEDLE_SHIZUKU_PROVIDER =
            toUtf16Le("rikka.shizuku.ShizukuProvider");
    private static final byte[] NEEDLE_DHIZUKU_PROVIDER =
            toUtf16Le("com.rosan.dhizuku.server.provider");

    private static final byte[][] ROOT_MANIFEST_WHITELIST = new byte[][] {
            toUtf16Le("org.mozilla.gecko"),
            toUtf16Le("MEIZUPUSH"),
            toUtf16Le("hk.alipay.wallet"),
            toUtf16Le("com.tencent.mm"),
            toUtf16Le("com.heytap."),
            toUtf16Le("com.netmera.Netmera"),
    };

    private static final Set<String> EXPLICIT_GMS_CONNECTED = Set.of(
            "com.anydesk.anydeskandroid"
    );

    private static final String[] ABI_DIRS = { "arm64-v8a", "armeabi-v7a" };

    // --- Static exact package sets per preset ---

    private static final Set<String> EXACT_CUSTOM_ROM = Set.of(
            "io.chaldeaprjkt.gamespace",
            "powersaver.pro",
            "lineageos.platform",
            "android.overlay.lineage"
    );

    private static final String[] CUSTOM_ROM_PREFIXES = {
            "lineageos.",
            "org.lineageos.",
            "com.android.settings.lineage.",
            "com.caf.",
            "org.calyxos.",
            "co.aospa.",
            "org.omnirom.",
            "org.protonaosp.",
            "org.evolution.",
            "org.evolutionx.",
            "org.lunaris.",
            "com.lunaris.",
            "com.android.axion.",
            "com.axion.",
            "com.crdroid.",
            "com.android.system.switch.",
            "com.accents.",
            "com.alpha.",
            "com.android.systemui.",
            "com.android.theme.",
            "com.bootleggers.",
            "com.custom.overlay.",
            "com.gnonymous.gvisualmod.",
            "com.libremobileos.",
            "com.andromeda.haptics",
            "com.nikgapps.",
            "com.potato.",
            "eu.xiaomi.",
            "org.neoteric.",
            "com.neoteric.",
            "com.penguin.",
            "org.clover.",
            "com.clover.",
            "org.penguin.",
            "com.pixelos.",
            "org.pixelos.",
            "com.resurrection.",
            "org.resurrection.",
    };

    private static final Set<String> EXACT_DETECTOR_APPS = Set.of(
            "com.reveny.nativecheck",
            "icu.nullptr.nativetest",
            "io.github.rabehx.securify",
            "com.zhenxi.hunter",
            "io.github.vvb2060.mahoshojo",
            "io.github.huskydg.memorydetector",
            "org.akanework.checker",
            "icu.nullptr.applistdetector",
            "com.byxiaorun.detector",
            "com.kimchangyoun.rootbeerFresh.sample",
            "com.androidfung.drminfo",
            "com.kikyps.crackme",
            "org.matrix.demo",
            "com.rem01gaming.disclosure",
            "luna.safe.luna",
            "com.AndroLua",
            "com.detect.mt",
            "io.liankong.riskdetector",
            "com.suisho.rc",
            "com.ahmed.security_tester",
            "id.my.pjm.qbcd_okr_dvii",
            "wu.Zygisk.Detector",
            "com.atominvention.rootchecker",
            "com.joeykrim.rootcheck",
            "com.longz.detector",
            "com.anycheck.app",
            "by.sheerboy.femboydetector",
            "com.juanma0511.rootdetector",
            "com.lingqing.detector",
            "com.android.nativetest",
            "com.youhu.laifu",
            "wu.Rookie.Detector",
            "com.fkjc.zcro",
            "wu.keyChain.test",
            "at.persie0.root_detection_app",
            "at.austriao.fake_gps_detector_app",
            "io.ngankbakaa.lineage.detector",
            "com.dexprotector.detector.envchecks",
            "krypton.tbsafetychecker",
            "gr.nikolasspyr.integritycheck",
            "com.henrikherzig.playintegritychecker",
            "com.thend.integritychecker",
            "com.flinkapps.safteynet",
            "com.eltavine.duckdetector",
            "com.bryancandi.knoxcheck"
    );

    private static final Set<String> EXACT_ROOT_APPS = Set.of(
            "io.github.a13e300.ksuwebui",
            "com.fox2code.mmm",
            "id.kuato.diskhealth",
            "com.sunilpaulmathew.debloater",
            "com.garyodernichts.downgrader",
            "eu.roggstar.getmitokens",
            "io.github.domi04151309.powerapp",
            "eu.roggstar.luigithehunter.batterycalibrate",
            "at.or.at.plugoffairplane",
            "tk.giesecke.phoenix",
            "com.corphish.nightlight.generic",
            "com.zinaro.cachecleanerwidget",
            "de.buttercookie.simbadroid",
            "simple.reboot.com",
            "ru.evgeniy.dpitunnel",
            "ca.mudar.fairphone.peaceofmind",
            "com.gitlab.giwiniswut.rwremount",
            "com.machiav3lli.backup",
            "com.bartixxx.opflashcontrol",
            "org.nuntius35.wrongpinshutdown",
            "ru.nsu.bobrofon.easysshfs",
            "x1125io.initdlight",
            "com.byyoung.setting",
            "web1n.stopapp",
            "org.adaway",
            "com.mrsep.ttlchanger",
            "mattecarra.accapp",
            "io.github.saeeddev94.pixelnr",
            "com.js.nowakelock",
            "me.twrp.twrpapp",
            "com.slash.batterychargelimit",
            "com.valhalla.thor",
            "me.itejo443.bindhosts",
            "com.softwarebakery.drivedroid",
            "com.tester.wpswpatester",
            "com.paget96.lsandroid",
            "ua.polodarb.gmsflags",
            "ua.polodarb.gmsflags.reborn",
            "com.tortel.syslog",
            "com.jhc.detach",
            "com.rk.taskmanager",
            "be.mygod.vpnhotspot",
            "com.emanuelef.remote_capture",
            "com.mayank.rucky",
            "org.csploit.android",
            "whid.usb.injector",
            "de.tu_darmstadt.seemoo.nexmon",
            "remote.hid.keyboard.client",
            "de.srlabs.snoopsnitch",
            "com.hijacker",
            "su.sniff.cepter",
            "me.jsonet.jshook",
            "com.simo.fhook",
            "com.omarea.vtools",
            "james.dsp",
            "flar2.exkernelmanager",
            "com.franco.kernel",
            "com.lybxlpsv.kernelmanager",
            "com.html6405.boefflakernelconfig",
            "ccc71.st.cpu",
            "com.umang96.radon",
            "com.rve.rvkernelmanager",
            "id.xms.xtrakernelmanager"
    );

    private static final String[] ROOT_LIB_NAMES = {
            "libkernelsu.so",
            "libapd.so",
            "libmagisk.so",
            "libmagiskboot.so",
            "libmmrl-file-manager.so",
            "libmmrl-kernelsu.so",
            "libzakoboot.so",
    };

    private static final String[] ROOT_ASSET_NAMES = {
            "gamma_profiles.json",
            "main.jar",
    };

    private static final Set<String> EXACT_SUS_APPS = Set.of(
            "com.reveny.vbmetafix.service",
            "berserker.android.apps.sshdroid",
            "com.iamaner.oneclickfreeze",
            "com.shamanland.privatescreenshots",
            "org.connectbot",
            "com.devolutions.remotedesktopmanager",
            "com.anydesk.anydeskandroid",
            "com.carriez.flutter_hbb",
            "com.happymod.apk",
            "com.pd.pdhelper",
            "cm.aptoide.pt",
            "com.speedsoftware.rootexplorer",
            "me.zhanghai.android.files",
            "com.lonelycatgames.Xplore",
            "org.fossify.filemanager",
            "com.amaze.filemanager",
            "com.ceco.gravitybox.unlocker"
    );

    private static final String[] SUS_PREFIXES = {
            "com.offsec.",
            "com.termux",
            "com.realvnc.",
            "nextapp.fx",
            "com.ghisler.",
            "ru.zdevs.",
            "com.mixplorer",
            "bin.mt.",
            "com.x0.strai.",
            "com.microsoft.rdc.",
            "com.teamviewer.",
    };

    private static final String[] SUS_ASSET_NAMES = {
            "APKEditor.pk8",
            "testkey.pk8",
            "key/testkey.pk8",
    };

    private static final Set<String> EXACT_SHIZUKU = Set.of(
            "com.rosan.dhizuku"
    );

    private static final Set<String> EXACT_XPOSED = Set.of(
            "org.frknkrc44.hma_oss",
            "com.tsng.hidemyapplist",
            "com.google.android.hmal"
    );

    private static final Map<String, Set<String>> STATIC_EXACT_MAP = Map.of(
            PRESET_CUSTOM_ROM, EXACT_CUSTOM_ROM,
            PRESET_DETECTOR_APPS, EXACT_DETECTOR_APPS,
            PRESET_ROOT_APPS, EXACT_ROOT_APPS,
            PRESET_XPOSED, EXACT_XPOSED,
            PRESET_SUS_APPS, EXACT_SUS_APPS,
            PRESET_SHIZUKU_DHIZUKU, EXACT_SHIZUKU,
            PRESET_ACCESSIBILITY_APPS, Collections.emptySet()
    );

    // Dynamic scanned membership per preset
    private final Map<String, Set<String>> mDynamicPresets = new ConcurrentHashMap<>();
    private final Set<String> mGmsConnectedPackages = ConcurrentHashMap.newKeySet();
    private final Set<String> mAllScannedPackages = ConcurrentHashMap.newKeySet();

    public AppHidePresetEngine() {
        for (String name : ALL_PRESET_NAMES) {
            mDynamicPresets.put(name, ConcurrentHashMap.newKeySet());
        }
    }

    @NonNull
    public static Set<String> getPresetNames() {
        return ALL_PRESET_NAMES;
    }

    public boolean containsPackage(@NonNull String presetName, @NonNull String packageName) {
        Set<String> exact = STATIC_EXACT_MAP.get(presetName);
        if (exact != null && exact.contains(packageName)) {
            return true;
        }
        Set<String> dyn = mDynamicPresets.get(presetName);
        return dyn != null && dyn.contains(packageName);
    }

    @NonNull
    public List<String> getPackagesForPreset(@NonNull String presetName) {
        Set<String> merged = new HashSet<>();
        Set<String> exact = STATIC_EXACT_MAP.get(presetName);
        if (exact != null) merged.addAll(exact);
        Set<String> dyn = mDynamicPresets.get(presetName);
        if (dyn != null) merged.addAll(dyn);
        List<String> sorted = new ArrayList<>(merged);
        Collections.sort(sorted);
        return sorted;
    }

    public boolean appHasGmsConnection(@NonNull String packageName) {
        return mGmsConnectedPackages.contains(packageName)
                || EXPLICIT_GMS_CONNECTED.contains(packageName);
    }

    /**
     * Reconciles or rebuilds preset membership across all installed applications.
     *
     * @return {@code true} if cache contents changed and should be persisted
     */
    public boolean reloadPresets(@NonNull Collection<ApplicationInfo> apps, boolean fromScratch) {
        Set<String> installed = new HashSet<>(apps.size());
        for (ApplicationInfo info : apps) {
            if (info != null && info.packageName != null) {
                installed.add(info.packageName);
            }
        }

        boolean changed = false;
        if (fromScratch) {
            for (Set<String> set : mDynamicPresets.values()) set.clear();
            mGmsConnectedPackages.clear();
            mAllScannedPackages.clear();
            changed = true;
        } else {
            if (mGmsConnectedPackages.removeIf(p -> !installed.contains(p))) changed = true;
            for (Set<String> set : mDynamicPresets.values()) {
                if (set.removeIf(p -> !installed.contains(p))) changed = true;
            }
            if (mAllScannedPackages.removeIf(p -> !installed.contains(p))) changed = true;
            if (mAllScannedPackages.containsAll(installed)) {
                return changed;
            }
        }

        // Deduplicate by packageName while scanning
        Set<String> seen = new HashSet<>();
        for (ApplicationInfo appInfo : apps) {
            if (appInfo == null || appInfo.packageName == null) continue;
            String pkg = appInfo.packageName;
            if (!seen.add(pkg)) continue;
            if (!fromScratch && mAllScannedPackages.contains(pkg)) continue;
            if (AppHideConstants.PACKAGES_SHOULD_NOT_HIDE.contains(pkg)) {
                mAllScannedPackages.add(pkg);
                continue;
            }
            if (classifyAppInfo(appInfo)) {
                changed = true;
            }
            mAllScannedPackages.add(pkg);
            changed = true;
        }
        return changed;
    }

    /**
     * Incrementally classifies a newly installed/updated package.
     *
     * @return {@code true} if cache changed
     */
    public boolean onPackageAdded(@NonNull ApplicationInfo appInfo) {
        String pkg = appInfo.packageName;
        if (pkg == null || AppHideConstants.PACKAGES_SHOULD_NOT_HIDE.contains(pkg)) {
            return false;
        }
        mAllScannedPackages.add(pkg);
        return classifyAppInfo(appInfo);
    }

    /**
     * Removes a fully uninstalled package from all dynamic caches.
     *
     * @return {@code true} if cache changed
     */
    public boolean onPackageRemoved(@NonNull String packageName) {
        boolean changed = mAllScannedPackages.remove(packageName);
        for (Set<String> set : mDynamicPresets.values()) {
            if (set.remove(packageName)) changed = true;
        }
        if (mGmsConnectedPackages.remove(packageName)) changed = true;
        return changed;
    }

    private boolean classifyAppInfo(@NonNull ApplicationInfo appInfo) {
        final String pkg = appInfo.packageName;
        final boolean isSystem = isSystemApp(appInfo);
        boolean changed = false;

        // 1. Name/path-based presets first (detector_apps must run before root/accessibility)
        boolean isDetector = EXACT_DETECTOR_APPS.contains(pkg) || matchesDetectorPattern(pkg);
        if (isDetector && !EXACT_DETECTOR_APPS.contains(pkg)) {
            changed |= mDynamicPresets.get(PRESET_DETECTOR_APPS).add(pkg);
        }

        if (!EXACT_CUSTOM_ROM.contains(pkg) && matchesCustomRom(appInfo)) {
            changed |= mDynamicPresets.get(PRESET_CUSTOM_ROM).add(pkg);
        }

        boolean isRootByName = !isDetector
                && !EXACT_ROOT_APPS.contains(pkg)
                && matchesRootNamePattern(pkg);
        if (isRootByName) {
            changed |= mDynamicPresets.get(PRESET_ROOT_APPS).add(pkg);
        }

        boolean isSusByName = !EXACT_SUS_APPS.contains(pkg) && matchesSusNamePattern(pkg);
        if (isSusByName) {
            changed |= mDynamicPresets.get(PRESET_SUS_APPS).add(pkg);
        }

        boolean isShizukuByName = !EXACT_SHIZUKU.contains(pkg) && pkg.startsWith("moe.shizuku.");
        if (isShizukuByName) {
            changed |= mDynamicPresets.get(PRESET_SHIZUKU_DHIZUKU).add(pkg);
        }

        // 2. Single-pass APK ZIP + binary AndroidManifest.xml inspection
        Set<String> apkPaths = new HashSet<>(2);
        if (appInfo.sourceDir != null) apkPaths.add(appInfo.sourceDir);
        if (appInfo.publicSourceDir != null) apkPaths.add(appInfo.publicSourceDir);

        for (String path : apkPaths) {
            File apkFile = new File(path);
            if (!apkFile.isFile() || !apkFile.canRead()) continue;
            try (ZipFile zip = new ZipFile(apkFile)) {
                // Xposed
                if (!containsPackage(PRESET_XPOSED, pkg)) {
                    if (zip.getEntry("assets/xposed_init") != null
                            || zip.getEntry("META-INF/xposed/module.prop") != null) {
                        changed |= mDynamicPresets.get(PRESET_XPOSED).add(pkg);
                    }
                }

                // Root libs / assets
                if (!isDetector && !containsPackage(PRESET_ROOT_APPS, pkg)) {
                    if (hasAnyLib(zip, ROOT_LIB_NAMES) || hasAnyAsset(zip, ROOT_ASSET_NAMES)) {
                        changed |= mDynamicPresets.get(PRESET_ROOT_APPS).add(pkg);
                    }
                }

                // Suspicious assets (APK editors / testkeys)
                if (!containsPackage(PRESET_SUS_APPS, pkg)) {
                    if (hasAnyAsset(zip, SUS_ASSET_NAMES)) {
                        changed |= mDynamicPresets.get(PRESET_SUS_APPS).add(pkg);
                    }
                }

                // Binary AndroidManifest.xml scan (single read per APK)
                boolean needGms = !appHasGmsConnection(pkg);
                boolean needRootManifest = !isDetector && !containsPackage(PRESET_ROOT_APPS, pkg);
                boolean needShizuku = !containsPackage(PRESET_SHIZUKU_DHIZUKU, pkg);
                boolean needA11y = !isSystem && !isDetector
                        && !containsPackage(PRESET_ACCESSIBILITY_APPS, pkg);

                if (needGms || needRootManifest || needShizuku || needA11y) {
                    byte[] manifest = readManifestBytes(zip);
                    if (manifest != null) {
                        if (needGms && (containsBytes(manifest, NEEDLE_GMS_PROP)
                                || containsBytes(manifest, NEEDLE_FIREBASE_PROP))) {
                            changed |= mGmsConnectedPackages.add(pkg);
                        }
                        if (needRootManifest
                                && !containsAnyBytes(manifest, ROOT_MANIFEST_WHITELIST)
                                && containsBytes(manifest, NEEDLE_ACCESS_SUPERUSER)) {
                            changed |= mDynamicPresets.get(PRESET_ROOT_APPS).add(pkg);
                        }
                        if (needShizuku && (containsBytes(manifest, NEEDLE_SHIZUKU_PROVIDER)
                                || containsBytes(manifest, NEEDLE_DHIZUKU_PROVIDER))) {
                            changed |= mDynamicPresets.get(PRESET_SHIZUKU_DHIZUKU).add(pkg);
                        }
                        if (needA11y && containsBytes(manifest, NEEDLE_BIND_ACCESSIBILITY)) {
                            changed |= mDynamicPresets.get(PRESET_ACCESSIBILITY_APPS).add(pkg);
                        }
                    }
                }
            } catch (Throwable t) {
                Slog.w(TAG, "Failed scanning APK for " + pkg + ": " + t.getMessage());
            }
        }

        return changed;
    }

    private static boolean matchesCustomRom(@NonNull ApplicationInfo appInfo) {
        String pkg = appInfo.packageName;
        if (appInfo.sourceDir != null
                && (appInfo.sourceDir.contains("_lineage")
                        || appInfo.sourceDir.contains("lineage_"))) {
            return true;
        }
        for (String prefix : CUSTOM_ROM_PREFIXES) {
            if (pkg.startsWith(prefix)) return true;
        }
        return pkg.endsWith(".evolution")
                || pkg.endsWith(".evolutionx")
                || pkg.endsWith(".overlay.fog");
    }

    private static boolean matchesDetectorPattern(@NonNull String pkg) {
        return pkg.startsWith("me.garfieldhan.")
                || pkg.contains("chunqiu")
                || pkg.contains("chuqniu")
                || pkg.endsWith(".duckdetector")
                || pkg.endsWith(".keyattestation");
    }

    private static boolean matchesRootNamePattern(@NonNull String pkg) {
        return pkg.startsWith("dev.ukanth.ufirewall")
                || pkg.endsWith(".viper4android")
                || pkg.endsWith(".viperfx")
                || pkg.startsWith("xzr.")
                || pkg.startsWith("moe.xzr.")
                || pkg.startsWith("org.lsposed")
                || pkg.contains(".busybox")
                || pkg.startsWith("com.drdisagree.iconify")
                || pkg.startsWith("com.dergoogler.mmrl")
                || pkg.endsWith(".magisk")
                || pkg.contains(".apatch.")
                || pkg.endsWith(".apatch")
                || pkg.startsWith("com.xayah.databackup")
                || pkg.startsWith("com.smartpack.")
                || pkg.startsWith("org.fdroid.fdroid.privileged");
    }

    private static boolean matchesSusNamePattern(@NonNull String pkg) {
        for (String prefix : SUS_PREFIXES) {
            if (pkg.startsWith(prefix)) return true;
        }
        return false;
    }

    private static boolean isSystemApp(@NonNull ApplicationInfo appInfo) {
        return (appInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                || (appInfo.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0;
    }

    private static boolean hasAnyLib(@NonNull ZipFile zip, @NonNull String[] libNames) {
        for (String lib : libNames) {
            for (String abi : ABI_DIRS) {
                if (zip.getEntry("lib/" + abi + "/" + lib) != null) return true;
            }
        }
        return false;
    }

    private static boolean hasAnyAsset(@NonNull ZipFile zip, @NonNull String[] assetNames) {
        for (String asset : assetNames) {
            if (zip.getEntry("assets/" + asset) != null) return true;
        }
        return false;
    }

    @Nullable
    private static byte[] readManifestBytes(@NonNull ZipFile zip) throws IOException {
        ZipEntry entry = zip.getEntry("AndroidManifest.xml");
        if (entry == null) return null;
        try (InputStream is = zip.getInputStream(entry)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream(
                    entry.getSize() > 0 && entry.getSize() < 2 * 1024 * 1024
                            ? (int) entry.getSize() : 16384);
            byte[] buf = new byte[8192];
            int n;
            while ((n = is.read(buf)) >= 0) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    /**
     * Converts ASCII text into the UTF-16LE byte pattern stored in Android binary XML string pools
     * (prefixed by leading NUL byte matching HMA-OSS {@code \u0000c\u0000o...} convention, or
     * standard UTF-16LE {@code c\0o\0...} — note binary XML stores UTF-16LE code units as
     * {@code ch, 0x00}, so a string preceded by its length/previous-char-high-byte naturally
     * has {@code 0x00, ch, 0x00, ...}; we match pure UTF-16LE {@code ch, 0x00} which is strictly
     * more accurate AND matches both!).
     */
    private static byte[] toUtf16Le(@NonNull String ascii) {
        return ascii.getBytes(StandardCharsets.UTF_16LE);
    }

    private static boolean containsAnyBytes(@NonNull byte[] haystack, @NonNull byte[][] needles) {
        for (byte[] needle : needles) {
            if (containsBytes(haystack, needle)) return true;
        }
        return false;
    }

    private static boolean containsBytes(@NonNull byte[] haystack, @NonNull byte[] needle) {
        final int hLen = haystack.length;
        final int nLen = needle.length;
        if (nLen == 0) return true;
        if (nLen > hLen) return false;
        final byte first = needle[0];
        final int max = hLen - nLen;
        for (int i = 0; i <= max; i++) {
            if (haystack[i] != first) {
                while (++i <= max && haystack[i] != first) {}
            }
            if (i <= max) {
                int j = i + 1;
                int end = j + nLen - 1;
                for (int k = 1; j < end && haystack[j] == needle[k]; j++, k++) {}
                if (j == end) return true;
            }
        }
        return false;
    }

    // --- Cache serialization ---

    @NonNull
    public String exportCacheJson() {
        try {
            JSONObject root = new JSONObject();
            JSONObject cacheObj = new JSONObject();
            for (Map.Entry<String, Set<String>> e : mDynamicPresets.entrySet()) {
                JSONArray arr = new JSONArray();
                for (String pkg : e.getValue()) arr.put(pkg);
                cacheObj.put(e.getKey(), arr);
            }
            root.put("cache", cacheObj);

            JSONArray riskyArr = new JSONArray();
            for (String pkg : mGmsConnectedPackages) riskyArr.put(pkg);
            root.put("riskyPackageCache", riskyArr);

            JSONArray allArr = new JSONArray();
            for (String pkg : mAllScannedPackages) allArr.put(pkg);
            root.put("allAppsList", allArr);
            return root.toString();
        } catch (JSONException e) {
            return "{}";
        }
    }

    public boolean importCacheJson(@NonNull String json) {
        try {
            JSONObject root = new JSONObject(json);
            JSONObject cacheObj = root.optJSONObject("cache");
            if (cacheObj != null) {
                Iterator<String> it = cacheObj.keys();
                while (it.hasNext()) {
                    String presetName = it.next();
                    Set<String> target = mDynamicPresets.get(presetName);
                    JSONArray arr = cacheObj.optJSONArray(presetName);
                    if (target != null && arr != null) {
                        for (int i = 0; i < arr.length(); i++) {
                            String pkg = arr.optString(i, null);
                            if (pkg != null && !pkg.isEmpty()) target.add(pkg);
                        }
                    }
                }
            }
            JSONArray riskyArr = root.optJSONArray("riskyPackageCache");
            if (riskyArr != null) {
                for (int i = 0; i < riskyArr.length(); i++) {
                    String pkg = riskyArr.optString(i, null);
                    if (pkg != null && !pkg.isEmpty()) mGmsConnectedPackages.add(pkg);
                }
            }
            JSONArray allArr = root.optJSONArray("allAppsList");
            if (allArr != null) {
                for (int i = 0; i < allArr.length(); i++) {
                    String pkg = allArr.optString(i, null);
                    if (pkg != null && !pkg.isEmpty()) mAllScannedPackages.add(pkg);
                }
            }
            return true;
        } catch (JSONException e) {
            Slog.w(TAG, "Failed to parse preset cache", e);
            return false;
        }
    }
}
