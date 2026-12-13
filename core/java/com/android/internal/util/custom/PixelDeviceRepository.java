/*
 * SPDX-FileCopyrightText: Evolution X
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.internal.util.custom;

import android.content.Context;
import android.os.Build;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.Set;

/**
 * @hide
 */
public final class PixelDeviceRepository {

    private static final String TAG = "PixelDeviceRepository";
    public static final String CACHE_KEY = "pi_pixel_device_cache";
    public static final String STABLE_CACHE_KEY = "pi_pixel_stable_device_cache";
    private static final int CACHE_VERSION = 2;
    private static final String GOOGLE_URL = "https://developer.android.com";
    private static final String FACTORY_IMAGES_URL = "https://developers.google.com/android/images";
    private static final String FLASH_URL = "https://flash.android.com";
    private static final String PIXEL_BULLETIN_URL =
            "https://source.android.com/docs/security/bulletin/pixel";
    private static final long WARM_CACHE_TTL_MS = 30L * 60 * 1000;
    private static final long CATALOG_CACHE_TTL_MS = 10L * 60 * 1000;
    private static final int FETCH_THREADS = 8;
    private static final int HTTP_CONNECT_TIMEOUT_MS = 10000;
    private static final int HTTP_READ_TIMEOUT_MS = 10000;
    private static final int HEAD_TIMEOUT_MS = 6000;

    private static final java.util.regex.Pattern FLASH_API_KEY_PATTERN =
            java.util.regex.Pattern.compile("AIza[0-9A-Za-z_-]{35}");
    private static final java.util.regex.Pattern FLASH_CLIENT_CONFIG_PATTERN =
            java.util.regex.Pattern.compile("data-client-config=\"([^\"]*)\"");
    private static final java.util.regex.Pattern ROW_PATTERN =
            java.util.regex.Pattern.compile(
                    "<tr id=\"([^\"]+)\">\\s*<td[^>]*>([^<]+)</td>",
                    java.util.regex.Pattern.DOTALL);

    private static volatile List<PixelProfile> sMemoryCache = null;
    private static volatile List<PixelProfile> sStableMemoryCache = null;
    private static final Object sFetchLock = new Object();
    private static final Object sStableFetchLock = new Object();
    private static volatile String sCachedFlashApiKey = null;
    private static volatile long sCachedFlashApiKeyAt = 0L;
    private static volatile String sCachedSecBulletinHtml = null;
    private static volatile long sCachedSecBulletinAt = 0L;
    private static volatile List<DeviceEntry> sCachedDeviceCatalog = null;
    private static volatile long sCachedDeviceCatalogAt = 0L;

    /** Lightweight device entry returned by {@link #fetchAvailableDevices()}. */
    public static final class DeviceEntry {
        public final String codename;
        public final String model;

        public DeviceEntry(String codename, String model) {
            this.codename = codename;
            this.model = model;
        }

        public String getCodename() { return codename; }
        public String getModel() { return model; }
    }

    public static final class PixelProfile {
        public final String codename;
        public final String model;
        public final String brand;
        public final String device;
        public final String product;
        public final String fingerprint;
        public final String buildId;
        public final String securityPatch;
        public final long fetchedAt;
        // Precise factory image publish date (yyyy-MM-dd), from the image's
        // Last-Modified header. Null when unavailable — callers fall back to
        // estimating from the canary month instead.
        public final String releaseDate;
        // True if this profile came from a Play/AOSP canary or beta build,
        // false if it was scraped from the public stable factory-images page
        // (used as a fallback when a device has no published canary yet).
        public final boolean isCanary;

        public PixelProfile(String codename, String model, String brand, String device,
                String product, String fingerprint, String buildId,
                String securityPatch, long fetchedAt) {
            this(codename, model, brand, device, product, fingerprint, buildId,
                    securityPatch, fetchedAt, null, true);
        }

        public PixelProfile(String codename, String model, String brand, String device,
                String product, String fingerprint, String buildId,
                String securityPatch, long fetchedAt, String releaseDate) {
            this(codename, model, brand, device, product, fingerprint, buildId,
                    securityPatch, fetchedAt, releaseDate, true);
        }

        public PixelProfile(String codename, String model, String brand, String device,
                String product, String fingerprint, String buildId,
                String securityPatch, long fetchedAt, String releaseDate, boolean isCanary) {
            this.codename      = codename;
            this.model         = model;
            this.brand         = brand;
            this.device        = device;
            this.product       = product;
            this.fingerprint   = fingerprint;
            this.buildId       = buildId;
            this.securityPatch = securityPatch;
            this.fetchedAt     = fetchedAt;
            this.releaseDate   = releaseDate;
            this.isCanary      = isCanary;
        }

        // Kotlin-style getters for compatibility with existing call sites
        public String getCodename()      { return codename; }
        public String getModel()         { return model; }
        public String getBrand()         { return brand; }
        public String getDevice()        { return device; }
        public String getProduct()       { return product; }
        public String getFingerprint()   { return fingerprint; }
        public String getBuildId()       { return buildId; }
        public String getSecurityPatch() { return securityPatch; }
        public long   getFetchedAt()     { return fetchedAt; }
        public String getReleaseDate()   { return releaseDate; }
        public boolean isCanary()        { return isCanary; }

        /** This profile's canary month (YYYY-MM), derived from securityPatch. */
        public String getCanaryMonth() {
            return securityPatch != null && securityPatch.length() >= 7
                    ? securityPatch.substring(0, 7) : null;
        }
    }

    public static final Map<String, String> DEVICE_MODEL_MAP;
    static {
        Map<String, String> m = new HashMap<>();
        m.put("oriole",    "Pixel 6");
        m.put("raven",     "Pixel 6 Pro");
        m.put("bluejay",   "Pixel 6a");
        m.put("panther",   "Pixel 7");
        m.put("cheetah",   "Pixel 7 Pro");
        m.put("lynx",      "Pixel 7a");
        m.put("felix",     "Pixel Fold");
        m.put("shiba",     "Pixel 8");
        m.put("husky",     "Pixel 8 Pro");
        m.put("akita",     "Pixel 8a");
        m.put("tangorpro", "Pixel Tablet");
        m.put("tokay",     "Pixel 9");
        m.put("caiman",    "Pixel 9 Pro");
        m.put("komodo",    "Pixel 9 Pro XL");
        m.put("comet",     "Pixel 9 Pro Fold");
        m.put("tegu",      "Pixel 9a");
        m.put("frankel",   "Pixel 10");
        m.put("blazer",    "Pixel 10 Pro");
        m.put("mustang",   "Pixel 10 Pro XL");
        m.put("rango",     "Pixel 10 Pro Fold");
        m.put("stallion",  "Pixel 10a");
        m.put("cubs",      "Pixel 11");
        m.put("grizzly",   "Pixel 11 Pro");
        m.put("kodiak",    "Pixel 11 Pro XL");
        m.put("yogi",      "Pixel 11 Pro Fold");
        m.put("formosan",  "Pixel 11a");
        m.put("galago",    "Pixel 12");
        m.put("sasquatch", "Pixel 12 Pro");
        m.put("silverback","Pixel 12 Pro XL");
        m.put("capuchin",  "Pixel 12 Pro Fold");
        DEVICE_MODEL_MAP = Collections.unmodifiableMap(m);
    }

    // Must be updated when a codename's *tier* (Pro XL vs Pro vs base vs a-series) is
    // confirmed — used only to pick the default codename, never to filter what the
    // network fetch returns. Newest-first; unranked/unknown codenames are simply not
    // eligible to become the default until added here.
    public static final List<String> GENERATION_ORDER = Collections.unmodifiableList(
            Arrays.asList(
                    // Pixel 11 series (current default tier: Pro XL)
                    "kodiak", "grizzly", "yogi", "cubs",
                    // Pixel 10 series
                    "mustang", "rango", "blazer", "frankel", "stallion",
                    // Pixel 9 series
                    "komodo", "caiman", "comet", "tokay", "tegu",
                    // Tablet
                    "tangorpro"
            ));

    // Device picker order, newest generation first (Pro XL, Pro, Fold, base, then a-series
    // within a generation). Display order only: it never filters what fetchFromNetwork()
    // returns, and a codename missing here is simply listed after the ranked ones.
    public static final List<String> PICKER_ORDER = Collections.unmodifiableList(
            Arrays.asList(
                    // Pixel 12 series
                    "silverback", "sasquatch", "capuchin", "galago",
                    // Pixel 11 series
                    "kodiak", "grizzly", "yogi", "cubs", "formosan",
                    // Pixel 10 series
                    "mustang", "rango", "blazer", "frankel", "stallion",
                    // Pixel 9 series
                    "komodo", "caiman", "comet", "tokay", "tegu",
                    // Tablet
                    "tangorpro",
                    // Pixel 8 series and Fold
                    "husky", "felix", "shiba", "akita",
                    // Pixel 7 series
                    "cheetah", "panther", "lynx",
                    // Pixel 6 series
                    "raven", "oriole", "bluejay"
            ));

    // The one device Play Integrity spoofing targets by default (and the only one
    // Evolver marks as recommended). The Pixel 6a canary print is reported to keep
    // RCS working, unlike the flagship canary prints. This is deliberately separate
    // from GENERATION_ORDER, which still drives the Pixel props spoof for other apps.
    public static final String PIF_DEFAULT_CODENAME = "bluejay";

    /** DEVICE_INITIAL_SDK_INT used when a device's launch SDK isn't known. */
    public static final String DEFAULT_INITIAL_SDK = "32";

    /**
     * SDK level a Pixel launched with, for DEVICE_INITIAL_SDK_INT and
     * ro.product.first_api_level. Keeps the first API level consistent with the
     * spoofed device instead of claiming the Pixel 6a's for every codename.
     */
    public static String getInitialSdkInt(String device) {
        final String known = getKnownInitialSdkInt(device);
        return clampInitialSdkToCurrent(known != null ? known : DEFAULT_INITIAL_SDK);
    }

    /**
     * Launch SDK for the config's DEVICE_INITIAL_SDK_INT. A known codename always gets
     * its table value, clamped to the running OS SDK_INT so a newer Pixel Canary profile
     * never reports a first API level higher than the running Android release. Only a
     * codename missing from the table falls back to [configured].
     */
    public static String resolveInitialSdkInt(String device, String configured) {
        final String known = getKnownInitialSdkInt(device);
        if (known != null) return clampInitialSdkToCurrent(known);
        return configured == null || configured.trim().isEmpty()
                ? null : clampInitialSdkToCurrent(configured.trim());
    }

    private static String clampInitialSdkToCurrent(String sdk) {
        if (sdk == null || Build.VERSION.SDK_INT <= 0) return sdk;
        try {
            int parsed = Integer.parseInt(sdk);
            if (parsed > Build.VERSION.SDK_INT) {
                return Integer.toString(Build.VERSION.SDK_INT);
            }
        } catch (NumberFormatException ignored) {}
        return sdk;
    }

    /** Launch SDK of a codename in the table, or null for an unknown or missing one. */
    private static String getKnownInitialSdkInt(String device) {
        if (device == null) return null;
        switch (device) {
            case "oriole":
            case "raven":
                return "31";
            case "bluejay":
                return "32";
            case "panther":
            case "cheetah":
            case "lynx":
            case "felix":
            case "tangorpro":
                return "33";
            case "shiba":
            case "husky":
            case "akita":
            case "tokay":
            case "caiman":
            case "komodo":
            case "comet":
                return "34";
            case "tegu":
                return "35";
            case "frankel":
            case "blazer":
            case "mustang":
            case "rango":
            case "stallion":
                return "36";
            case "cubs":
            case "grizzly":
            case "kodiak":
            case "yogi":
            case "formosan":
                return "37";
            default:
                return null;
        }
    }

    /**
     * Security patch ("YYYY-MM-DD") encoded in a Pixel build ID: CP3A.260905.009 is
     * 2026-09-05. For configs that carry no SECURITY_PATCH, so the device's own patch
     * date doesn't show next to a spoofed fingerprint. Null if [buildId] has no
     * well-formed YYMMDD segment.
     */
    public static String securityPatchFromBuildId(String buildId) {
        if (buildId == null) return null;
        final int firstDot = buildId.indexOf('.');
        final int secondDot = firstDot < 0 ? -1 : buildId.indexOf('.', firstDot + 1);
        if (firstDot < 0 || secondDot != firstDot + 7) return null;
        final String yymmdd = buildId.substring(firstDot + 1, secondDot);
        for (int i = 0; i < yymmdd.length(); i++) {
            final char c = yymmdd.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        final int month = Integer.parseInt(yymmdd.substring(2, 4));
        final int day = Integer.parseInt(yymmdd.substring(4, 6));
        if (month < 1 || month > 12 || day < 1 || day > 31) return null;
        return "20" + yymmdd.substring(0, 2) + "-" + yymmdd.substring(2, 4) + "-"
                + yymmdd.substring(4, 6);
    }

    /**
     * Android release to report for [fingerprint] (brand/product/device:release/id/...).
     * A Canary fingerprint carries the literal "CANARY" where the release goes, which no
     * app can read as a version, so that case takes this ROM's own release instead. Null
     * when there is neither.
     */
    public static String releaseFromFingerprint(String fingerprint) {
        if (fingerprint != null) {
            final int colon = fingerprint.indexOf(':');
            final int slash = colon < 0 ? -1 : fingerprint.indexOf('/', colon + 1);
            if (slash > colon + 1) {
                final String release = fingerprint.substring(colon + 1, slash);
                if (!release.equalsIgnoreCase("CANARY")) return release;
            }
        }
        final String own = Build.VERSION.RELEASE;
        return own == null || own.isEmpty() ? null : own;
    }

    /**
     * Returns the codename Play Integrity spoofing should use: the Pixel 6a when it
     * is in [available], otherwise the newest ranked phone per GENERATION_ORDER.
     */
    public static String getDefaultPifCodename(List<PixelProfile> available) {
        for (PixelProfile p : available) {
            if (PIF_DEFAULT_CODENAME.equals(p.codename)) return PIF_DEFAULT_CODENAME;
        }
        return getDefaultPhoneCodename(available);
    }

    // Shared default spoof target packages — single source of truth used by both
    // PixelPropsUtils (runtime) and PixelPropsSettings (UI), rather than three
    // separately-maintained copies.
    public static final Set<String> DEFAULT_PP_TARGETS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "com.amazon.avod.thirdpartyclient",
                    "com.android.chrome",
                    "com.breel.wallpapers20",
                    "com.disney.disneyplus",
                    "com.google.android.aicore",
                    "com.google.android.apps.accessibility.magnifier",
                    "com.google.android.apps.ai.icons",
                    "com.google.android.apps.aiwallpapers",
                    "com.google.android.apps.bard",
                    "com.google.android.apps.customization.pixel",
                    "com.google.android.apps.emojiwallpaper",
                    "com.google.android.apps.pixel.agent",
                    "com.google.android.apps.pixel.creativeassistant",
                    "com.google.android.apps.pixel.customizationbundle",
                    "com.google.android.apps.pixel.nowplaying",
                    "com.google.android.apps.pixel.psi",
                    "com.google.android.apps.pixel.subzero",
                    "com.google.android.apps.pixel.support",
                    "com.google.android.apps.privacy.wildlife",
                    "com.google.android.apps.subscriptions.red",
                    "com.google.android.apps.wallpaper",
                    "com.google.android.apps.wallpaper.pixel",
                    "com.google.android.apps.weather",
                    "com.google.android.googlequicksearchbox",
                    "com.google.android.pcs",
                    "com.google.android.wallpaper.effects",
                    "com.google.pixel.livewallpaper",
                    "com.microsoft.android.smsorganizer",
                    "com.nhs.online.nhsonline",
                    "com.nothing.smartcenter",
                    "com.realme.link",
                    "in.startv.hotstar",
                    "jp.id_credit_sp2.android"
            )));

    /**
     * Returns the newest ranked codename present in [available], per GENERATION_ORDER.
     * Unranked/unrecognized codenames (e.g. a not-yet-confirmed Pixel 11 tier) are
     * never auto-selected as default — add them to GENERATION_ORDER once confirmed.
     */
    public static String getDefaultPhoneCodename(List<PixelProfile> available) {
        Set<String> present = new HashSet<>();
        for (PixelProfile p : available) present.add(p.codename);
        for (String c : GENERATION_ORDER) {
            if (present.contains(c)) return c;
        }
        return "kodiak";
    }

    public static String getDefaultPhoneCodename() {
        return getDefaultPhoneCodename(FALLBACK_PROFILES);
    }

    // Hardcoded fallback profiles — only used when network fails AND cache is empty
    public static final List<PixelProfile> FALLBACK_PROFILES;
    private static final List<PixelProfile> STABLE_FALLBACK_PROFILES;
    static {
        List<PixelProfile> f = new ArrayList<>();
        f.add(new PixelProfile("kodiak",    "Pixel 11 Pro XL",   "google", "kodiak",    "kodiak",
                "google/kodiak/kodiak:17/CD1A.261005.003/16262255:user/release-keys",
                "CD1A.261005.003", "2026-10-05", 0L, null, false));
        f.add(new PixelProfile("mustang",   "Pixel 10 Pro XL",   "google", "mustang",   "mustang",
                "google/mustang/mustang:17/CP3A.261005.005/16271449:user/release-keys",
                "CP3A.261005.005", "2026-10-05", 0L, null, false));
        f.add(new PixelProfile("tangorpro", "Pixel Tablet",      "google", "tangorpro", "tangorpro",
                "google/tangorpro/tangorpro:17/CP3A.261005.002.A1/16269273:user/release-keys",
                "CP3A.261005.002.A1", "2026-10-05", 0L, null, false));
        f.add(new PixelProfile("bluejay",   "Pixel 6a",          "google", "bluejay",   "bluejay_beta",
                "google/bluejay_beta/bluejay:CANARY/ZP11.260918.007/16484274:user/release-keys",
                "ZP11.260918.007", "2026-10-05", 0L, null, true));
        FALLBACK_PROFILES = Collections.unmodifiableList(f);
        List<PixelProfile> stable = new ArrayList<>();
        for (PixelProfile profile : f) {
            if (!profile.isCanary) stable.add(profile);
        }
        STABLE_FALLBACK_PROFILES = Collections.unmodifiableList(stable);
    }

    /**
     * True if both timestamps fall in the same calendar year+month, using the
     * device's default timezone. Used to gate re-fetching to once per month
     * rather than a rolling window, matching canary's actual release cadence.
     */
    private static boolean isSameMonth(long a, long b) {
        java.util.Calendar ca = java.util.Calendar.getInstance();
        ca.setTimeInMillis(a);
        java.util.Calendar cb = java.util.Calendar.getInstance();
        cb.setTimeInMillis(b);
        return ca.get(java.util.Calendar.YEAR) == cb.get(java.util.Calendar.YEAR)
                && ca.get(java.util.Calendar.MONTH) == cb.get(java.util.Calendar.MONTH);
    }

    private PixelDeviceRepository() {}

    /**
     * Returns cached profiles if fresh, otherwise fetches from network.
     * Must be called from a background thread.
     * Falls back to hardcoded profiles if network fails and cache is empty.
     */
    public static List<PixelProfile> getProfiles(Context context, boolean forceRefresh) {
        synchronized (sFetchLock) {
            List<PixelProfile> cached = readCache(context);
            long fetchedAt = cached.isEmpty() ? 0L : cached.get(0).fetchedAt;
            // Canary profiles turn over roughly once a month; re-fetching within the
            // same calendar month just re-downloads the same builds. Only treat the
            // cache as stale once the wall-clock month has actually rolled over.
            boolean stale = cached.isEmpty() || !isSameMonth(fetchedAt, System.currentTimeMillis());

            if (!forceRefresh && !stale) {
                sMemoryCache = cached;
                return cached;
            }

            List<PixelProfile> fresh = Collections.emptyList();
            try {
                fresh = fetchFromNetwork();
            } catch (Exception e) {
                Log.w(TAG, "Network fetch failed: " + e.getMessage());
            }

            if (!fresh.isEmpty()) {
                writeCache(context, fresh);
                return fresh;
            } else {
                sMemoryCache = cached.isEmpty() ? FALLBACK_PROFILES : cached;
                return sMemoryCache;
            }
        }
    }

    public static List<PixelProfile> getProfiles(Context context) {
        return getProfiles(context, false);
    }

    /**
     * Same caching/refresh contract as getProfiles(), but returns stable-only
     * profiles for every device Google currently lists on the public
     * factory-images page. PixelPropsSettings uses this instead of
     * getProfiles() — spoofing device props as a canary/beta build is more
     * likely to look anomalous than spoofing a real shipped build, so props
     * spoofing should only ever offer stable fingerprints. PlayIntegrityFix
     * keeps using getProfiles() (canary-first, stable-fallback per device).
     */
    public static List<PixelProfile> getStableProfiles(Context context, boolean forceRefresh) {
        synchronized (sStableFetchLock) {
            List<PixelProfile> cached = readCache(context, STABLE_CACHE_KEY);
            long fetchedAt = cached.isEmpty() ? 0L : cached.get(0).fetchedAt;
            boolean stale = cached.isEmpty() || !isSameMonth(fetchedAt, System.currentTimeMillis());

            if (!forceRefresh && !stale) {
                sStableMemoryCache = cached;
                return cached;
            }

            List<PixelProfile> fresh = Collections.emptyList();
            try {
                fresh = fetchAllStableProfilesFromNetwork();
            } catch (Exception e) {
                Log.w(TAG, "Stable network fetch failed: " + e.getMessage());
            }

            if (!fresh.isEmpty()) {
                writeCache(context, fresh, STABLE_CACHE_KEY);
                return fresh;
            } else {
                sStableMemoryCache = cached.isEmpty() ? STABLE_FALLBACK_PROFILES : cached;
                return sStableMemoryCache;
            }
        }
    }

    public static List<PixelProfile> getStableProfiles(Context context) {
        return getStableProfiles(context, false);
    }

    /**
     * Validates that a fingerprint string matches the expected Android format:
     * brand/product/device:VERSION/ID/INCREMENTAL:TYPE/KEYS
     */
    public static boolean isValidFingerprint(String fp) {
        if (fp == null) return false;
        return fp.matches("^[^/]+/[^/]+/[^:]+:[^/]+/[^/]+/[^:]+:[^/]+/[^:]+$");
    }

    /**
     * Returns days elapsed since a YYYY-MM-DD security patch date, or null if
     * unparseable.
     */
    public static Long getPatchAgeDays(String patch) {
        try {
            java.text.SimpleDateFormat sdf =
                    new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US);
            java.util.Date d = sdf.parse(patch);
            if (d == null) return null;
            return (System.currentTimeMillis() - d.getTime()) / (1000L * 60 * 60 * 24);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Returns days remaining until a canary profile's estimated expiry (~6 weeks
     * from its release date, falling back to the 1st of its canary month), or
     * null if unparseable. Negative once expired.
     */
    public static Long getDaysUntilExpiry(String canaryMonth, String releaseDate) {
        try {
            java.text.SimpleDateFormat sdf =
                    new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US);
            String base = (releaseDate != null && !releaseDate.isEmpty())
                    ? releaseDate : canaryMonth + "-01";
            java.util.Date parsed = sdf.parse(base);
            if (parsed == null) return null;
            long expiry = parsed.getTime() + 42L * 24 * 60 * 60 * 1000;
            return (expiry - System.currentTimeMillis()) / (1000L * 60 * 60 * 24);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Returns a single profile by codename from cache.
     * Falls back to kodiak (mobile) or tangorpro (tablet) if not found.
     * Safe to call from any thread.
     */
    public static PixelProfile getProfileByCodename(Context context, String codename,
            boolean isTablet) {
        return getProfileByCodename(context, codename, isTablet, false);
    }

    /** Returns a shipped app-spoof profile without performing network I/O. */
    public static PixelProfile getStableProfileByCodename(Context context, String codename,
            boolean isTablet) {
        return getProfileByCodename(context, codename, isTablet, true);
    }

    private static PixelProfile getProfileByCodename(Context context, String codename,
            boolean isTablet, boolean stableOnly) {
        final List<PixelProfile> fallbacks = stableOnly
                ? STABLE_FALLBACK_PROFILES : FALLBACK_PROFILES;
        final String defaultCodename = isTablet ? "tangorpro" : getDefaultPhoneCodename();
        try {
            List<PixelProfile> cached = stableOnly ? sStableMemoryCache : sMemoryCache;
            if (cached == null) {
                cached = readCache(context, stableOnly ? STABLE_CACHE_KEY : CACHE_KEY);
                if (stableOnly) {
                    sStableMemoryCache = cached;
                } else {
                    sMemoryCache = cached;
                }
            }
            PixelProfile result = findByCodename(cached, codename);
            // An explicit selection wins even when only its offline profile exists.
            if (result == null) result = findByCodename(fallbacks, codename);
            if (result == null) result = findByCodename(cached, defaultCodename);
            if (result == null) result = findByCodename(fallbacks, defaultCodename);
            return result;
        } catch (Exception e) {
            Log.w(TAG, "getProfileByCodename failed, using fallback: " + e.getMessage());
            PixelProfile result = findByCodename(fallbacks, codename);
            return result != null ? result : findByCodename(fallbacks, defaultCodename);
        }
    }

    private static PixelProfile findByCodename(List<PixelProfile> list, String codename) {
        for (PixelProfile p : list) {
            if (p.codename.equals(codename)) return p;
        }
        return null;
    }

    public static List<PixelProfile> readCache(Context context) {
        return readCache(context, CACHE_KEY);
    }

    public static List<PixelProfile> readCache(Context context, String key) {
        if (context == null) return Collections.emptyList();
        try {
            String json = Settings.Secure.getString(context.getContentResolver(), key);
            if (json == null || json.isEmpty()) return Collections.emptyList();
            JSONArray arr = new JSONArray(json);
            List<PixelProfile> result = new ArrayList<>();
            if (arr.length() == 0) return Collections.emptyList();
            if (arr.getJSONObject(0).optInt("cacheVersion", 1) != CACHE_VERSION)
                return Collections.emptyList();
            for (int i = 0; i < arr.length(); i++) {
                try {
                    JSONObject o = arr.getJSONObject(i);
                    result.add(new PixelProfile(
                            o.getString("codename"),
                            o.getString("model"),
                            o.getString("brand"),
                            o.getString("device"),
                            o.getString("product"),
                            o.getString("fingerprint"),
                            o.getString("buildId"),
                            o.getString("securityPatch"),
                            o.getLong("fetchedAt"),
                            o.optString("releaseDate", null),
                            o.optBoolean("isCanary", true) // legacy cache entries were canary-only
                    ));
                } catch (Exception ignored) {}
            }
            return result;
        } catch (Exception e) {
            Log.w(TAG, "Cache read failed: " + e.getMessage());
            return Collections.emptyList();
        }
    }

    public static void writeCache(Context context, List<PixelProfile> profiles) {
        writeCache(context, profiles, CACHE_KEY);
    }

    public static void writeCache(Context context, List<PixelProfile> profiles, String key) {
        List<PixelProfile> snapshot = Collections.unmodifiableList(new ArrayList<>(profiles));
        if (CACHE_KEY.equals(key)) {
            sMemoryCache = snapshot;
        } else if (STABLE_CACHE_KEY.equals(key)) {
            sStableMemoryCache = snapshot;
        }
        if (context == null) return;
        try {
            JSONArray arr = new JSONArray();
            for (PixelProfile p : snapshot) {
                JSONObject o = new JSONObject();
                o.put("cacheVersion",  CACHE_VERSION);
                o.put("codename",      p.codename);
                o.put("model",         p.model);
                o.put("brand",         p.brand);
                o.put("device",        p.device);
                o.put("product",       p.product);
                o.put("fingerprint",   p.fingerprint);
                o.put("buildId",       p.buildId);
                o.put("securityPatch", p.securityPatch);
                o.put("fetchedAt",     p.fetchedAt);
                if (p.releaseDate != null) o.put("releaseDate", p.releaseDate);
                o.put("isCanary", p.isCanary);
                arr.put(o);
            }
            String json = arr.toString();
            if (json.length() > 7500) {
                Log.w(TAG, "Cache JSON too large (" + json.length() + " chars), trimming to newest entries");
                // Drop oldest entries (tail of list) until it fits
                while (arr.length() > 1) {
                    arr.remove(arr.length() - 1);
                    json = arr.toString();
                    if (json.length() <= 7500) break;
                }
            }
            Settings.Secure.putString(context.getContentResolver(), key, json);
        } catch (Exception e) {
            Log.w(TAG, "Cache write failed: " + e.getMessage());
        }
    }

    /**
     * Fetches the live Pixel Canary/Beta device list (codename + friendly model name)
     * without crawling every device's Flashstation build JSON. Warms the Flash Tool API
     * key and Pixel Security Bulletin in parallel so a subsequent
     * {@link #fetchProfileForDevice} completes in under a second.
     */
    public static List<DeviceEntry> fetchAvailableDevices() throws Exception {
        return fetchAvailableDevices(false);
    }

    public static List<DeviceEntry> fetchAvailableDevices(boolean forceRefresh) throws Exception {
        long now = System.currentTimeMillis();
        List<DeviceEntry> warm = sCachedDeviceCatalog;
        if (!forceRefresh && warm != null && !warm.isEmpty()
                && (now - sCachedDeviceCatalogAt) < CATALOG_CACHE_TTL_MS) {
            return warm;
        }

        long t0 = android.os.SystemClock.elapsedRealtime();
        ExecutorService pool = newFetchPool(4);
        try {
            // Wave 1: versions index + Flash Tool API key + Pixel Security Bulletin in parallel
            Future<String> versionsFuture = pool.submit(() -> readUrl(GOOGLE_URL + "/about/versions"));
            Future<String> flashFuture = (getWarmFlashApiKey() == null)
                    ? pool.submit(() -> {
                        try {
                            String key = extractFlashApiKey(readUrl(FLASH_URL));
                            if (key != null) {
                                sCachedFlashApiKey = key;
                                sCachedFlashApiKeyAt = System.currentTimeMillis();
                            }
                            return key;
                        } catch (Exception e) {
                            Log.w(TAG, "Warm Flash API key fetch failed: " + e.getMessage());
                            return null;
                        }
                    })
                    : null;
            Future<String> bulletinFuture = (getWarmSecBulletinHtml() == null)
                    ? pool.submit(() -> {
                        try {
                            String html = readUrl(PIXEL_BULLETIN_URL);
                            if (html != null && !html.isEmpty()) {
                                sCachedSecBulletinHtml = html;
                                sCachedSecBulletinAt = System.currentTimeMillis();
                            }
                            return html;
                        } catch (Exception e) {
                            Log.w(TAG, "Warm Pixel bulletin fetch failed: " + e.getMessage());
                            return null;
                        }
                    })
                    : null;

            String versionsHtml = versionsFuture.get();
            List<Integer> knownVersions = new ArrayList<>();
            java.util.regex.Matcher vm = java.util.regex.Pattern.compile(
                    "https://developer\\.android\\.com/about/versions/(\\d+)")
                    .matcher(versionsHtml);
            Set<Integer> seen = new HashSet<>();
            while (vm.find()) {
                int v = Integer.parseInt(vm.group(1));
                if (seen.add(v)) knownVersions.add(v);
            }
            Collections.sort(knownVersions, Collections.reverseOrder());
            if (knownVersions.isEmpty()) return Collections.emptyList();

            // Also try maxVersion+1 in case a new release isn't linked yet
            List<Integer> versions = new ArrayList<>();
            versions.add(knownVersions.get(0) + 1);
            versions.addAll(knownVersions);

            // Wave 2: probe top 2 candidate versions concurrently (avoids sequential 404/empty stall)
            List<String> bestPaths = null;
            int probeCount = Math.min(2, versions.size());
            List<Future<List<String>>> versionFutures = new ArrayList<>(probeCount);
            for (int i = 0; i < probeCount; i++) {
                final int ver = versions.get(i);
                versionFutures.add(pool.submit(() -> fetchDownloadPathsForVersion(ver)));
            }
            for (int i = 0; i < probeCount; i++) {
                try {
                    List<String> paths = versionFutures.get(i).get();
                    if (paths != null && !paths.isEmpty()) {
                        bestPaths = paths;
                        break;
                    }
                } catch (Exception ignored) {
                }
            }
            if (bestPaths == null) {
                for (int i = probeCount; i < versions.size(); i++) {
                    List<String> paths = fetchDownloadPathsForVersion(versions.get(i));
                    if (paths != null && !paths.isEmpty()) {
                        bestPaths = paths;
                        break;
                    }
                }
            }
            if (bestPaths == null || bestPaths.isEmpty()) return Collections.emptyList();

            // Wave 3: fetch OTA and Factory Image download pages in parallel
            List<Future<String>> pageFutures = new ArrayList<>(bestPaths.size());
            for (final String path : bestPaths) {
                pageFutures.add(pool.submit(() -> {
                    try {
                        return readUrl(GOOGLE_URL + path);
                    } catch (Exception e) {
                        return "";
                    }
                }));
            }

            Map<String, String> scrapedModelNames = new HashMap<>();
            List<String> deviceCodenames = new ArrayList<>();
            Set<String> seenDevices = new HashSet<>();
            for (Future<String> pf : pageFutures) {
                String sourceHtml;
                try {
                    sourceHtml = pf.get();
                } catch (Exception e) {
                    continue;
                }
                if (sourceHtml == null || sourceHtml.isEmpty()) continue;
                java.util.regex.Matcher rm = ROW_PATTERN.matcher(sourceHtml);
                while (rm.find()) {
                    String device = rm.group(1).trim();
                    String modelName = rm.group(2).trim();
                    if (seenDevices.add(device)) {
                        deviceCodenames.add(device);
                    }
                    if (!modelName.isEmpty() && !scrapedModelNames.containsKey(device)) {
                        scrapedModelNames.put(device, modelName);
                    }
                }
            }

            // Best-effort wait for already-in-flight warm fetches so next single-device fetch is instant
            awaitQuietly(flashFuture, 2500);
            awaitQuietly(bulletinFuture, 2500);

            List<DeviceEntry> entries = new ArrayList<>(deviceCodenames.size());
            for (String codename : deviceCodenames) {
                String model = scrapedModelNames.getOrDefault(codename,
                        DEVICE_MODEL_MAP.getOrDefault(
                                codename, "Unknown Pixel (" + codename + ")"));
                entries.add(new DeviceEntry(codename, model));
            }
            if (!entries.isEmpty()) {
                List<DeviceEntry> unmodifiable = Collections.unmodifiableList(entries);
                sCachedDeviceCatalog = unmodifiable;
                sCachedDeviceCatalogAt = System.currentTimeMillis();
                Log.i(TAG, "Fetched " + unmodifiable.size() + " canary devices in "
                        + (android.os.SystemClock.elapsedRealtime() - t0) + "ms");
                return unmodifiable;
            }
            return Collections.emptyList();
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * Fetches the latest Canary (or stable fallback) profile for ONE specific Pixel codename
     * and merges it into the persistent device cache. Avoids crawling all 20+ devices when only
     * one device is needed (interactive picker selection or default auto-refresh).
     */
    public static PixelProfile fetchProfileForDevice(Context context, String codename,
            String modelHint) {
        if (codename == null || codename.isEmpty()) return null;
        long t0 = android.os.SystemClock.elapsedRealtime();
        try {
            String apiKey = ensureFlashApiKey();
            String bulletinHtml = ensureSecBulletinHtml();
            if (apiKey == null) return null;

            long now = System.currentTimeMillis();
            CanaryRaw raw = fetchCanaryRaw(codename, apiKey, null);
            PixelProfile profile;
            if (raw != null) {
                String releaseDate = fetchLastModifiedDate(raw.factoryImageUrl);
                String securityPatch = resolveSecurityPatch(raw.id, raw.canaryId, bulletinHtml);
                String product = codename + "_beta";
                String fingerprint = "google/" + product + "/" + codename
                        + ":CANARY/" + raw.id + "/" + raw.incremental + ":user/release-keys";
                String model = (modelHint != null && !modelHint.isEmpty())
                        ? modelHint
                        : DEVICE_MODEL_MAP.getOrDefault(
                                codename, "Unknown Pixel (" + codename + ")");
                profile = new PixelProfile(
                        codename, model, "google", codename, product,
                        fingerprint, raw.id, securityPatch, now, releaseDate);
            } else {
                // No canary yet for this codename — fall back to its newest stable build
                String imagesHtml = readUrl(FACTORY_IMAGES_URL);
                String scrapedName = scrapeHeadingName(codename, imagesHtml);
                if (scrapedName == null && modelHint != null && !modelHint.isEmpty()) {
                    scrapedName = modelHint;
                }
                profile = fetchStableProfile(codename, imagesHtml, now, scrapedName);
            }

            if (profile != null) {
                mergeProfileIntoCache(context, profile);
                Log.i(TAG, "Fetched profile for " + codename + " (" + profile.buildId
                        + ", patch=" + profile.securityPatch + ") in "
                        + (android.os.SystemClock.elapsedRealtime() - t0) + "ms");
            }
            return profile;
        } catch (Exception e) {
            Log.w(TAG, "Single-device fetch failed for " + codename + ": " + e.getMessage());
            return null;
        }
    }

    private static void mergeProfileIntoCache(Context context, PixelProfile profile) {
        if (context == null || profile == null) return;
        synchronized (sFetchLock) {
            List<PixelProfile> existing = new ArrayList<>(readCache(context));
            boolean replaced = false;
            for (int i = 0; i < existing.size(); i++) {
                if (profile.codename.equals(existing.get(i).codename)) {
                    existing.set(i, profile);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                existing.add(0, profile);
            }
            writeCache(context, existing);
        }
    }

    private static final class CanaryRaw {
        final String id;
        final String incremental;
        final String canaryId;
        final String factoryImageUrl;

        CanaryRaw(String id, String incremental, String canaryId, String factoryImageUrl) {
            this.id = id;
            this.incremental = incremental;
            this.canaryId = canaryId;
            this.factoryImageUrl = factoryImageUrl;
        }
    }

    private static List<String> fetchDownloadPathsForVersion(int version) {
        try {
            String latestHtml = readUrl(GOOGLE_URL + "/about/versions/" + version);
            // Factory image (".../download") and OTA (".../download-ota") pages, for
            // either a QPR or the base release.
            java.util.regex.Matcher pm = java.util.regex.Pattern.compile(
                    "href=\"(/about/versions/" + version
                    + "(?:/qpr(\\d+))?/download(-ota)?)\"").matcher(latestHtml);
            int bestQpr = -1;
            List<String[]> pages = new ArrayList<>();
            while (pm.find()) {
                int qprNum = pm.group(2) == null ? 0 : Integer.parseInt(pm.group(2));
                pages.add(new String[] { pm.group(1), String.valueOf(qprNum) });
                if (qprNum > bestQpr) bestQpr = qprNum;
            }
            if (pages.isEmpty()) return Collections.emptyList();

            List<String> paths = new ArrayList<>();
            for (String[] page : pages) {
                if (Integer.parseInt(page[1]) != bestQpr || paths.contains(page[0])) continue;
                if (page[0].endsWith("-ota")) paths.add(0, page[0]);
                else paths.add(page[0]);
            }
            return paths;
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private static CanaryRaw fetchCanaryRaw(String device, String apiKey,
            AtomicBoolean rateLimited) throws Exception {
        if (rateLimited != null && rateLimited.get()) return null;
        String product = device + "_beta";
        URLConnection conn = new URL(
                "https://content-flashstation-pa.googleapis.com/v1/builds"
                + "?product=" + product + "&key=" + apiKey)
                .openConnection();
        conn.setRequestProperty("Referer", FLASH_URL);
        conn.setRequestProperty("X-Goog-Api-Key", apiKey);
        conn.setConnectTimeout(HTTP_CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(HTTP_READ_TIMEOUT_MS);
        String buildsJson;
        try (InputStream is = conn.getInputStream()) {
            buildsJson = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        if (!buildsJson.trim().startsWith("{")) {
            if (rateLimited != null) rateLimited.set(true);
            Log.w(TAG, "flashstation rate-limited at " + product);
            return null;
        }

        JSONObject root = new JSONObject(buildsJson);
        JSONArray buildsArray = root.optJSONArray("flashstationBuild");
        if (buildsArray == null) return null;

        String id = null;
        String incremental = null;
        String canaryId = null;
        String factoryImageUrl = null;
        long bestBuildId = -1;

        for (int i = 0; i < buildsArray.length(); i++) {
            JSONObject b = buildsArray.optJSONObject(i);
            if (b == null) continue;
            JSONObject meta = b.optJSONObject("previewMetadata");
            if (meta == null || !meta.optBoolean("canary")) continue;
            String rc = b.optString("releaseCandidateName");
            String bid = b.optString("buildId");
            if (rc.isEmpty() || bid.isEmpty()) continue;
            long rank;
            try {
                rank = Long.parseLong(bid);
            } catch (NumberFormatException e) {
                rank = 0;
            }
            if (rank <= bestBuildId) continue;
            bestBuildId = rank;
            id = rc;
            incremental = bid;
            String mid = meta.optString("id");
            canaryId = mid.contains("canary-") ? mid : null;
            String fiUrl = b.optString("factoryImageDownloadUrl");
            if (fiUrl.isEmpty()) fiUrl = meta.optString("factoryImageDownloadUrl");
            factoryImageUrl = fiUrl.isEmpty() ? null : fiUrl;
        }
        if (id == null || incremental == null) return null;
        return new CanaryRaw(id, incremental, canaryId, factoryImageUrl);
    }

    private static List<PixelProfile> fetchFromNetwork() throws Exception {
        long t0 = android.os.SystemClock.elapsedRealtime();
        List<DeviceEntry> devices = fetchAvailableDevices(true);
        if (devices.isEmpty()) return Collections.emptyList();

        String apiKey = ensureFlashApiKey();
        if (apiKey == null) return Collections.emptyList();
        String bulletinHtml = ensureSecBulletinHtml();

        long now = System.currentTimeMillis();
        AtomicBoolean rateLimited = new AtomicBoolean(false);
        Object imagesLock = new Object();
        String[] imagesHtmlHolder = new String[1];
        boolean[] imagesFetchFailed = new boolean[1];

        ExecutorService pool = newFetchPool(Math.min(FETCH_THREADS, Math.max(1, devices.size())));
        try {
            // Fetch all device canary builds in parallel
            List<Future<CanaryRaw>> rawFutures = new ArrayList<>(devices.size());
            for (final DeviceEntry entry : devices) {
                rawFutures.add(pool.submit(() -> {
                    try {
                        return fetchCanaryRaw(entry.codename, apiKey, rateLimited);
                    } catch (Exception e) {
                        Log.w(TAG, "Failed to fetch canary build for "
                                + entry.codename + ": " + e.getMessage());
                        return null;
                    }
                }));
            }

            CanaryRaw[] raws = new CanaryRaw[devices.size()];
            // Deduplicate Last-Modified HEAD requests by release wave (canaryId|buildId):
            // Google publishes all devices in a canary wave on the same date, cutting ~20 HEAD
            // requests down to 1-2 parallel requests.
            Map<String, String> releaseKeyToUrl = new HashMap<>();
            for (int i = 0; i < devices.size(); i++) {
                try {
                    raws[i] = rawFutures.get(i).get();
                } catch (Exception ignored) {
                }
                if (raws[i] != null && raws[i].factoryImageUrl != null) {
                    String key = (raws[i].canaryId != null ? raws[i].canaryId : "")
                            + "|" + raws[i].id;
                    releaseKeyToUrl.putIfAbsent(key, raws[i].factoryImageUrl);
                }
            }

            Map<String, String> releaseDates = new ConcurrentHashMap<>();
            if (!releaseKeyToUrl.isEmpty()) {
                List<Future<?>> headFutures = new ArrayList<>(releaseKeyToUrl.size());
                for (final Map.Entry<String, String> e : releaseKeyToUrl.entrySet()) {
                    headFutures.add(pool.submit(() -> {
                        String d = fetchLastModifiedDate(e.getValue());
                        if (d != null) releaseDates.put(e.getKey(), d);
                    }));
                }
                for (Future<?> hf : headFutures) {
                    awaitQuietly(hf, HEAD_TIMEOUT_MS + 1000L);
                }
            }

            List<PixelProfile> profiles = new ArrayList<>(devices.size());
            for (int i = 0; i < devices.size(); i++) {
                DeviceEntry entry = devices.get(i);
                CanaryRaw raw = raws[i];
                if (raw == null) {
                    if (rateLimited.get()) continue;
                    String imagesHtml;
                    synchronized (imagesLock) {
                        if (imagesFetchFailed[0]) continue;
                        if (imagesHtmlHolder[0] == null) {
                            try {
                                imagesHtmlHolder[0] = readUrl(FACTORY_IMAGES_URL);
                            } catch (Exception e) {
                                Log.w(TAG, "Stable fallback failed: " + e.getMessage());
                                imagesFetchFailed[0] = true;
                                continue;
                            }
                        }
                        imagesHtml = imagesHtmlHolder[0];
                    }
                    String scrapedName = scrapeHeadingName(entry.codename, imagesHtml);
                    PixelProfile stable = fetchStableProfile(
                            entry.codename, imagesHtml, now,
                            scrapedName != null ? scrapedName : entry.model);
                    if (stable != null) {
                        profiles.add(stable);
                    }
                    continue;
                }

                String securityPatch = resolveSecurityPatch(raw.id, raw.canaryId, bulletinHtml);
                String releaseKey = (raw.canaryId != null ? raw.canaryId : "") + "|" + raw.id;
                String releaseDate = releaseDates.get(releaseKey);
                String product = entry.codename + "_beta";
                String fingerprint = "google/" + product + "/" + entry.codename
                        + ":CANARY/" + raw.id + "/" + raw.incremental + ":user/release-keys";
                profiles.add(new PixelProfile(
                        entry.codename, entry.model, "google", entry.codename, product,
                        fingerprint, raw.id, securityPatch, now, releaseDate));
            }

            Log.i(TAG, "Fetched " + profiles.size() + " profiles in "
                    + (android.os.SystemClock.elapsedRealtime() - t0) + "ms");
            return profiles;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * The Flash Tool key lives in the page's data-client-config attribute (HTML-escaped
     * JSON). Look there first so another Google key on the page is never picked up,
     * and only fall back to scanning the whole page.
     */
    private static String extractFlashApiKey(String html) {
        if (html == null || html.isEmpty()) return null;
        java.util.regex.Matcher cm = FLASH_CLIENT_CONFIG_PATTERN.matcher(html);
        if (cm.find()) {
            java.util.regex.Matcher km = FLASH_API_KEY_PATTERN.matcher(cm.group(1));
            if (km.find()) return km.group();
        }
        java.util.regex.Matcher km = FLASH_API_KEY_PATTERN.matcher(html);
        return km.find() ? km.group() : null;
    }

    private static String getWarmFlashApiKey() {
        String key = sCachedFlashApiKey;
        return (key != null && (System.currentTimeMillis() - sCachedFlashApiKeyAt) < WARM_CACHE_TTL_MS)
                ? key : null;
    }

    private static String ensureFlashApiKey() {
        String key = getWarmFlashApiKey();
        if (key != null) return key;
        try {
            key = extractFlashApiKey(readUrl(FLASH_URL));
            if (key != null) {
                sCachedFlashApiKey = key;
                sCachedFlashApiKeyAt = System.currentTimeMillis();
            }
            return key;
        } catch (Exception e) {
            Log.w(TAG, "Failed fetching Flash Tool API key: " + e.getMessage());
            return null;
        }
    }

    private static String getWarmSecBulletinHtml() {
        String html = sCachedSecBulletinHtml;
        return (html != null && (System.currentTimeMillis() - sCachedSecBulletinAt) < WARM_CACHE_TTL_MS)
                ? html : null;
    }

    private static String ensureSecBulletinHtml() {
        String html = getWarmSecBulletinHtml();
        if (html != null) return html;
        try {
            html = readUrl(PIXEL_BULLETIN_URL);
            if (html != null && !html.isEmpty()) {
                sCachedSecBulletinHtml = html;
                sCachedSecBulletinAt = System.currentTimeMillis();
            }
            return html;
        } catch (Exception e) {
            Log.w(TAG, "Failed fetching Pixel Security Bulletin: " + e.getMessage());
            return null;
        }
    }

    private static String resolveSecurityPatch(String id, String canaryId, String bulletinHtml) {
        String securityPatch = patchFromBuildId(id);
        if (canaryId != null) {
            java.util.regex.Matcher cm = java.util.regex.Pattern.compile(
                    "canary-(\\d{4})(\\d{2})").matcher(canaryId);
            if (cm.find()) {
                String ym = cm.group(1) + "-" + cm.group(2);
                if (bulletinHtml != null && !bulletinHtml.isEmpty()) {
                    java.util.regex.Matcher bm = java.util.regex.Pattern.compile(
                            "<td>(" + java.util.regex.Pattern.quote(ym) + "-\\d{2})</td>")
                            .matcher(bulletinHtml);
                    if (bm.find()) {
                        return bm.group(1);
                    }
                }
                securityPatch = ym + "-05";
            }
        }
        return securityPatch;
    }

    private static ExecutorService newFetchPool(int threads) {
        return Executors.newFixedThreadPool(threads, r -> {
            Thread t = new Thread(r, "PixelRepoFetch");
            t.setDaemon(true);
            return t;
        });
    }

    private static void awaitQuietly(Future<?> f, long timeoutMs) {
        if (f == null) return;
        try {
            f.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (Exception ignored) {
        }
    }

    /**
     * Scrapes the public factory-images page for every device section it
     * lists, returning each device's newest published stable build. This
     * feeds PixelPropsSettings (which only ever spoofs a stable, shipped
     * build — never a canary/beta one) and doubles as auto-discovery for
     * newly announced codenames: a device shows up here, with a real
     * fingerprint and a name pulled straight from its page heading, the
     * moment Google publishes a stable factory image for it — no
     * DEVICE_MODEL_MAP edit required to pick it up.
     *
     * NOTE: the "<h2 id=...>" heading pattern below is a best-effort match
     * against the current page structure, same as the rest of the scraping
     * in this file — if Google reformats the page, this (and
     * fetchStableProfile below) is the first place to check.
     */
    private static List<PixelProfile> fetchAllStableProfilesFromNetwork() throws Exception {
        String imagesHtml = readUrl(FACTORY_IMAGES_URL);
        long now = System.currentTimeMillis();
        List<PixelProfile> profiles = new ArrayList<>();

        java.util.regex.Matcher headingMatcher = java.util.regex.Pattern.compile(
                "<h2 id=\"([a-z0-9]+)\"[^>]*>(.*?)</h2>",
                java.util.regex.Pattern.DOTALL).matcher(imagesHtml);

        List<String> codenames = new ArrayList<>();
        Map<String, String> scrapedNames = new HashMap<>();
        while (headingMatcher.find()) {
            String codename = headingMatcher.group(1);
            String headingText = headingMatcher.group(2).replaceAll("<[^>]+>", "").trim();
            // Strip a trailing "(codename)" so what's left is just the model
            // name, e.g. "Pixel 6a (bluejay)" -> "Pixel 6a".
            String name = headingText.replaceFirst(
                    "^[\"\u201c]?" + java.util.regex.Pattern.quote(codename) + "[\"\u201d]?\\s+for\\s+", "").trim();
            codenames.add(codename);
            if (!name.isEmpty()) scrapedNames.put(codename, name);
        }

        for (String device : codenames) {
            try {
                PixelProfile stable = fetchStableProfile(
                        device, imagesHtml, now, scrapedNames.get(device));
                if (stable == null) continue;
                profiles.add(stable);
            } catch (Exception e) {
                Log.w(TAG, "Stable scrape failed for " + device + ": " + e.getMessage());
            }
        }
        return profiles;
    }

    /**
     * Scrapes just the display name for a single device's "<h2 id=...>"
     * heading on the factory-images page, without walking the whole page.
     * Used by the inline per-device fallback in fetchFromNetwork() so it
     * gets the same real scraped name as fetchAllStableProfilesFromNetwork()
     * instead of falling back to the (possibly stale/missing) static
     * DEVICE_MODEL_MAP entry for a brand-new codename.
     */
    private static String scrapeHeadingName(String device, String imagesHtml) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "<h2 id=\"" + java.util.regex.Pattern.quote(device) + "\"[^>]*>(.*?)</h2>",
                java.util.regex.Pattern.DOTALL).matcher(imagesHtml);
        if (!m.find()) return null;
        String headingText = m.group(1).replaceAll("<[^>]+>", "").trim();
        String name = headingText.replaceFirst(
                "^[\"\u201c]?" + java.util.regex.Pattern.quote(device) + "[\"\u201d]?\\s+for\\s+", "").trim();
        return name.isEmpty() ? null : name;
    }

    /**
     * scrapedName, when non-null, is preferred over DEVICE_MODEL_MAP so a
     * device with no static map entry (e.g. a just-announced codename) still
     * gets a real model name instead of "Unknown Pixel (codename)".
     */
    private static PixelProfile fetchStableProfile(
            String device, String imagesHtml, long now, String scrapedName) {
        java.util.regex.Matcher sectionMatcher = java.util.regex.Pattern.compile(
                "<h2 id=\"" + java.util.regex.Pattern.quote(device) + "\"[^>]*>.*?</table>",
                java.util.regex.Pattern.DOTALL).matcher(imagesHtml);
        if (!sectionMatcher.find()) return null;
        String section = sectionMatcher.group(0);

        // Table rows are listed oldest-first, so the LAST match is the newest
        // published build.
        java.util.regex.Matcher rowMatcher = java.util.regex.Pattern.compile(
                "<td>([^<]+)</td>\\s*<td><a href=\"https://flash\\.android\\.com/build/(\\d+)\\?target="
                        + java.util.regex.Pattern.quote(device) + "-user&signed\">Flash</a>",
                java.util.regex.Pattern.DOTALL).matcher(section);
        String versionText = null;
        String flashBuildId = null;
        while (rowMatcher.find()) {
            versionText = rowMatcher.group(1);
            flashBuildId = rowMatcher.group(2);
        }
        if (versionText == null || flashBuildId == null) return null;

        // e.g. "17.0.0 (CD1A.260714.001.A9, Aug 2026)"
        java.util.regex.Matcher fieldMatcher = java.util.regex.Pattern.compile(
                "(\\d+)\\.\\d+\\.\\d+ \\(([^,]+),\\s*(\\w+)\\s+(\\d{4})").matcher(versionText);
        if (!fieldMatcher.find()) return null;
        String majorVersion = fieldMatcher.group(1);
        String buildId = fieldMatcher.group(2).trim();
        String monthName = fieldMatcher.group(3);
        String year = fieldMatcher.group(4);

        String model = (scrapedName != null) ? scrapedName
                : DEVICE_MODEL_MAP.getOrDefault(device, "Unknown Pixel (" + device + ")");
        String securityPatch = year + "-" + monthNumber(monthName) + "-05";
        // Stable images use the bare codename as both device and product; the
        // Flash Tool build id doubles as the fingerprint "incremental" value,
        // matching the convention already used by FALLBACK_PROFILES.
        String fingerprint = "google/" + device + "/" + device + ":" + majorVersion
                + "/" + buildId + "/" + flashBuildId + ":user/release-keys";

        return new PixelProfile(device, model, "google", device, device, fingerprint,
                buildId, securityPatch, now, null, false);
    }

    /**
     * Derives YYYY-MM-05 from the YYMMDD segment of a build id, e.g.
     * "ZP11.260618.005" -> "2026-06-05". Used when the canary metadata carries
     * no month; falls back to a fixed date if the id has no such segment.
     */
    private static String patchFromBuildId(String id) {
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("\\.(\\d{2})(0[1-9]|1[0-2])\\d{2}\\.").matcher(id);
        return m.find() ? "20" + m.group(1) + "-" + m.group(2) + "-05" : "2026-05-05";
    }

    private static String monthNumber(String month) {
        switch (month.substring(0, Math.min(3, month.length())).toLowerCase(java.util.Locale.US)) {
            case "jan": return "01";
            case "feb": return "02";
            case "mar": return "03";
            case "apr": return "04";
            case "may": return "05";
            case "jun": return "06";
            case "jul": return "07";
            case "aug": return "08";
            case "sep": return "09";
            case "oct": return "10";
            case "nov": return "11";
            default:    return "12";
        }
    }

    private static String fetchPartialUrl(String url, int maxBytes) throws Exception {
        URLConnection conn = new URL(url).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(15000);
        InputStream input = conn.getInputStream();
        try {
            byte[] buf = new byte[512];
            StringBuilder sb = new StringBuilder();
            int total = 0;
            while (total < maxBytes) {
                int read = input.read(buf);
                if (read == -1) break;
                sb.append(new String(buf, 0, read, StandardCharsets.ISO_8859_1));
                total += read;
            }
            return sb.toString();
        } finally {
            input.close();
        }
    }

    private static String readUrl(String url) throws Exception {
        URLConnection conn = new URL(url).openConnection();
        conn.setConnectTimeout(HTTP_CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(HTTP_READ_TIMEOUT_MS);
        InputStream input = conn.getInputStream();
        try {
            byte[] bytes = input.readAllBytes();
            return new String(bytes, StandardCharsets.UTF_8);
        } finally {
            input.close();
        }
    }

    /**
     * HEAD-requests a factory image URL to read its Last-Modified header,
     * giving a precise release date instead of assuming the 1st of the
     * canary month. Returns a yyyy-MM-dd string, or null if unavailable.
     */
    private static String fetchLastModifiedDate(String url) {
        if (url == null || url.isEmpty()) return null;
        try {
            java.net.HttpURLConnection conn =
                    (java.net.HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("HEAD");
            conn.setConnectTimeout(HEAD_TIMEOUT_MS);
            conn.setReadTimeout(HEAD_TIMEOUT_MS);
            String lastModified = conn.getHeaderField("Last-Modified");
            conn.disconnect();
            if (lastModified == null) return null;
            java.text.SimpleDateFormat httpFmt = new java.text.SimpleDateFormat(
                    "EEE, dd MMM yyyy HH:mm:ss zzz", java.util.Locale.US);
            java.util.Date parsed = httpFmt.parse(lastModified);
            if (parsed == null) return null;
            return new java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(parsed);
        } catch (Exception e) {
            return null;
        }
    }
}
