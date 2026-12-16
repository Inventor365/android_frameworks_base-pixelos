/*
 * Copyright (C) 2026 YukiVerse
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

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.Signature;
import android.content.pm.SigningDetails;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;

/**
 * Process-local cached controls for ROM-native Package Manager options.
 *
 * <p>Activated exclusively inside {@code system_server} (UID 1000) via
 * {@link #init(Context, Handler)}. In all application processes every getter stays {@code false}
 * with zero IPC or allocation overhead so stock cryptographic and manifest verification remains
 * untouched outside system package installation.
 *
 * @hide
 */
public final class PackageManagerControls {

    /** @hide */
    public static final String KEY_ALLOW_DOWNGRADE = "pm_downgrade_allowed";
    /** @hide */
    public static final String KEY_BYPASS_SIGNATURE_VERIFICATION =
            "pm_bypass_signature_verification";
    /** @hide */
    public static final String KEY_BYPASS_MIN_SDK = "pm_bypass_min_sdk";
    /** @hide */
    public static final String KEY_ALLOW_LEGACY_INSTALL = "pm_allow_legacy_install";
    /** @hide */
    public static final String KEY_BYPASS_ARSC_ALIGNMENT = "pm_bypass_arsc_alignment";
    /** @hide */
    public static final String KEY_DISABLE_VERIFICATION_AGENT = "pm_disable_verification_agent";

    private static final String[] ALL_KEYS = {
        KEY_ALLOW_DOWNGRADE,
        KEY_BYPASS_SIGNATURE_VERIFICATION,
        KEY_BYPASS_MIN_SDK,
        KEY_ALLOW_LEGACY_INSTALL,
        KEY_BYPASS_ARSC_ALIGNMENT,
        KEY_DISABLE_VERIFICATION_AGENT,
    };

    /**
     * Deterministic fallback X.509 certificate used only when signature verification bypass is
     * enabled and an APK has no recoverable certificates at all.
     */
    private static final String FALLBACK_SIGNATURE_HEX =
            "308203c6308202aea003020102021426d148b7c65944abcf3a683b4c3dd3b139c4ec85300d06092a8648"
            + "86f70d01010b05003074310b3009060355040613025553311330110603550408130a43616c69666f72"
            + "6e6961311630140603550407130d4d6f756e7461696e205669657731143012060355040a130b476f6f"
            + "676c6520496e632e3110300e060355040b1307416e64726f69643110300e06035504031307416e6472"
            + "6f6964301e170d3139303130323138353233385a170d3439303130323138353233385a3074310b3009"
            + "060355040613025553311330110603550408130a43616c69666f726e6961311630140603550407130d"
            + "4d6f756e7461696e205669657731143012060355040a130b476f6f676c6520496e632e3110300e0603"
            + "55040b1307416e64726f69643110300e06035504031307416e64726f696430820122300d06092a8648"
            + "86f70d01010105000382010f003082010a028201010087fcde48d9beaeba37b733a397ae586fb42b6c"
            + "3f4ce758dc3ef1327754a049b58f738664ece587994f1c6362f98c9be5fe82c72177260c390781f74a"
            + "10a8a6f05a6b5ca0c7c5826e15526d8d7f0e74f2170064896b0cf32634a388e1a975ed6bab10744d9b"
            + "371cba85069834bf098f1de0205cdee8e715759d302a64d248067a15b9beea11b61305e367ac71b1a8"
            + "98bf2eec7342109c9c5813a579d8a1b3e6a3fe290ea82e27fdba748a663f73cca5807cff1e4ad6f3cc"
            + "ca7c02945926a47279d1159599d4ecf01c9d0b62e385c6320a7a1e4ddc9833f237e814b34024b9ad10"
            + "8a5b00786ea15593a50ca7987cbbdc203c096eed5ff4bf8a63d27d33ecc963990203010001a350304e"
            + "300c0603551d13040530030101ff301d0603551d0e04160414a361efb002034d596c3a60ad7b033201"
            + "2a16aee3301f0603551d23041830168014a361efb002034d596c3a60ad7b0332012a16aee3300d0609"
            + "2a864886f70d01010b0500038201010022ccb684a7a8706f3ee7c81d6750fd662bf39f84805862040b"
            + "625ddf378eeefae5a4f1f283deea61a3c7f8e7963fd745415153a531912b82b596e7409287ba26fb80"
            + "cedba18f22ae3d987466e1fdd88e440402b2ea2819db5392cadee501350e81b8791675ea1a2ed7ef76"
            + "96dff273f13fb742bb9625fa12ce9c2cb0b7b3d94b21792f1252b1d9e4f7012cb341b62ff556e6864b"
            + "40927e942065d8f0f51273fcda979b8832dd5562c79acf719de6be5aee2a85f89265b071bf38339e2d"
            + "31041bc501d5e0c034ab1cd9c64353b10ee70b49274093d13f733eb9d3543140814c72f8e003f301c7"
            + "a00b1872cc008ad55e26df2e8f07441002c4bcb7dc746745f0db";

    private static volatile boolean sInitialized;
    private static volatile boolean sAllowDowngrade;
    private static volatile boolean sBypassSignatureVerification;
    private static volatile boolean sBypassMinSdk;
    private static volatile boolean sAllowLegacyInstall;
    private static volatile boolean sBypassArscAlignment;
    private static volatile boolean sDisableVerificationAgent;
    private static volatile Signature[] sFallbackSignatures;
    private static volatile SigningDetails sFallbackSigningDetails;

    private PackageManagerControls() {}

    /** @hide */
    public static void init(@NonNull Context context, @NonNull Handler handler) {
        if (Process.myUid() != Process.SYSTEM_UID) {
            return;
        }
        if (sInitialized) {
            return;
        }
        final ContentResolver cr = context.getContentResolver();
        reload(cr);
        final ContentObserver observer = new ContentObserver(handler) {
            @Override
            public void onChange(boolean selfChange, @Nullable Uri uri) {
                reload(cr);
            }
        };
        for (String key : ALL_KEYS) {
            cr.registerContentObserver(
                    Settings.Global.getUriFor(key), false, observer, UserHandle.USER_ALL);
        }
        sInitialized = true;
    }

    private static void reload(@NonNull ContentResolver cr) {
        sAllowDowngrade = Settings.Global.getInt(cr, KEY_ALLOW_DOWNGRADE, 0) != 0;
        sBypassSignatureVerification =
                Settings.Global.getInt(cr, KEY_BYPASS_SIGNATURE_VERIFICATION, 0) != 0;
        sBypassMinSdk = Settings.Global.getInt(cr, KEY_BYPASS_MIN_SDK, 0) != 0;
        sAllowLegacyInstall = Settings.Global.getInt(cr, KEY_ALLOW_LEGACY_INSTALL, 0) != 0;
        sBypassArscAlignment = Settings.Global.getInt(cr, KEY_BYPASS_ARSC_ALIGNMENT, 0) != 0;
        sDisableVerificationAgent =
                Settings.Global.getInt(cr, KEY_DISABLE_VERIFICATION_AGENT, 0) != 0;
    }

    /** @hide */
    public static boolean isAllowDowngrade() {
        return sAllowDowngrade;
    }

    /** @hide */
    public static boolean isBypassSignatureVerification() {
        return sBypassSignatureVerification;
    }

    /** @hide */
    public static boolean isBypassMinSdk() {
        return sBypassMinSdk;
    }

    /** @hide */
    public static boolean isAllowLegacyInstall() {
        return sAllowLegacyInstall;
    }

    /** @hide */
    public static boolean isBypassArscAlignment() {
        return sBypassArscAlignment;
    }

    /** @hide */
    public static boolean isDisableVerificationAgent() {
        return sDisableVerificationAgent;
    }

    /** @hide */
    @NonNull
    public static Signature[] getFallbackSignatures() {
        Signature[] sigs = sFallbackSignatures;
        if (sigs == null) {
            sigs = new Signature[] { new Signature(FALLBACK_SIGNATURE_HEX) };
            sFallbackSignatures = sigs;
        }
        return sigs;
    }

    /** @hide */
    @NonNull
    public static SigningDetails getFallbackSigningDetails() {
        SigningDetails details = sFallbackSigningDetails;
        if (details == null) {
            try {
                details = new SigningDetails(
                        getFallbackSignatures(), SigningDetails.SignatureSchemeVersion.JAR);
            } catch (java.security.cert.CertificateException e) {
                details = SigningDetails.UNKNOWN;
            }
            sFallbackSigningDetails = details;
        }
        return details;
    }

    /**
     * Returns {@code true} for internal Global settings keys that must stay completely invisible
     * to non-system / non-platform applications (returning {@code null} and omitted from bulk
     * queries, identical to nonexistent keys on stock builds).
     *
     * @hide
     */
    public static boolean isHiddenGlobalSettingKey(@Nullable String name) {
        if (name == null) {
            return false;
        }
        return switch (name) {
            case KEY_ALLOW_DOWNGRADE,
                    KEY_BYPASS_SIGNATURE_VERIFICATION,
                    KEY_BYPASS_MIN_SDK,
                    KEY_ALLOW_LEGACY_INSTALL,
                    KEY_BYPASS_ARSC_ALIGNMENT,
                    KEY_DISABLE_VERIFICATION_AGENT,
                    Settings.Global.HIDE_SCREEN_CAPTURE_STATUS,
                    Settings.Global.PLAY_STORE_DETACH_ENABLED,
                    Settings.Global.PLAY_STORE_DETACH_APPS -> true;
            default -> false;
        };
    }
}
