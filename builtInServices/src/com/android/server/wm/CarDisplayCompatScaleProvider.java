/*
 * Copyright (C) 2023 The Android Open Source Project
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
package com.android.server.wm;

import static android.content.pm.ApplicationInfo.FLAG_SYSTEM;
import static android.content.pm.FeatureInfo.FLAG_REQUIRED;
import static android.content.pm.PackageManager.FEATURE_AUTOMOTIVE;
import static android.content.pm.PackageManager.GET_ACTIVITIES;
import static android.content.pm.PackageManager.GET_CONFIGURATIONS;
import static android.content.pm.PackageManager.GET_META_DATA;
import static android.content.pm.PackageManager.MATCH_DIRECT_BOOT_AWARE;
import static android.content.pm.PackageManager.MATCH_DIRECT_BOOT_UNAWARE;
import static android.content.pm.PackageManager.SIGNATURE_MATCH;
import static android.view.Display.DEFAULT_DISPLAY;
import static android.view.Display.INVALID_DISPLAY;

import static com.android.server.wm.CarDisplayCompatConfig.ANY_PACKAGE;
import static com.android.server.wm.CarDisplayCompatConfig.DEFAULT_SCALE;

import static java.lang.Math.abs;

import android.annotation.Hide;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.annotation.UserIdInt;
import android.app.ActivityTaskManager;
import android.car.builtin.util.Slogf;
import android.car.feature.Flags;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.FeatureInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageManager.ApplicationInfoFlags;
import android.content.pm.PackageManager.PackageInfoFlags;
import android.content.res.CompatScaleWrapper;
import android.content.res.CompatibilityInfo.CompatScale;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Environment;
import android.os.Handler;
import android.os.ServiceSpecificException;
import android.os.UserHandle;
import android.provider.Settings;
import android.util.ArrayMap;
import android.util.AtomicFile;
import android.util.Log;
import android.util.SparseArray;
import android.util.SparseIntArray;

import com.android.car.internal.util.IndentingPrintWriter;
import com.android.internal.annotations.VisibleForTesting;

import org.xmlpull.v1.XmlPullParserException;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.locks.StampedLock;

/**
 * Automotive implementation of {@link CompatScaleProvider}
 * This class is responsible for providing different scaling factor for some automotive specific
 * packages.
 */
@Hide
public class CarDisplayCompatScaleProvider implements CompatScaleProvider,
        ActivityInterceptorCallback {
    private static final String TAG = CarDisplayCompatScaleProvider.class.getSimpleName();

    static final String FEATURE_CAR_DISPLAY_COMPATIBILITY =
            "android.software.car.display_compatibility";
    @VisibleForTesting
    static final String PLATFORM_PACKAGE_NAME = "android";
    private static final String CONFIG_PATH = "etc/display_compat_config.xml";
    @VisibleForTesting
    static final int USER_NULL = -10000;
    @VisibleForTesting
    static final float NO_SCALE = 0f;
    @VisibleForTesting
    static final float OPT_OUT = -1 * DEFAULT_SCALE;
    private static final int ERROR_CODE_NO_PACKAGE = -100;
    @VisibleForTesting
    static final String DISPLAYCOMPAT_SETTINGS_SECURE_KEY =
            FEATURE_CAR_DISPLAY_COMPATIBILITY + ":settings:secure";
    @VisibleForTesting
    static final String DATA_SCHEME_PACKAGE = "package";

    @NonNull
    private final ActivityTaskManagerService mAtms;
    @NonNull
    private final PackageManager mPackageManager;
    @NonNull
    private final Context mContext;
    @NonNull
    private final CarDisplayCompatHelper mDisplayCompatHelper;

    @NonNull
    // Class-level variable to store the last dumped configuration
    private String mLastConfigDump = "";
    // {@link StampedLock} is used for 2 reasons
    // 1) the # of reads is way higher than # of writes.
    // 2) {@code ReentrantReadWriteLock} is not very efficient.
    private final StampedLock mConfigLock = new StampedLock();
    // @GuardedBy("mConfigLock")
    // TODO(b/343755550): add back when error-prone supports {@link StampedLock}
    @NonNull
    private CarDisplayCompatConfig mConfig;
    /**
     * Cache to store whether a package requires display compatibility.
     * Key of {@link SparseArray} is the {@code userId}.
     * Value is an {@link ArrayMap} where the key is the {@code packageName} (String)
     * and the value is whether the package requires display compatibility (Boolean).
     */
    // @GuardedBy("mConfigLock")
    // TODO(b/343755550): add back when error-prone supports {@link StampedLock}
    private final SparseArray<ArrayMap<String, Boolean>> mRequiresDisplayCompatCache =
            new SparseArray<>();

    // TODO(b/345248202): can this be private
    @VisibleForTesting
    @Nullable
    ContentObserver mSettingsContentObserver;

    // TODO(b/345248202): can this be private
    @VisibleForTesting
    BroadcastReceiver mPackageChangeReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getData() == null) {
                return;
            }
            String packageName = intent.getData().getSchemeSpecificPart();
            if (isDebugLoggable()) {
                Slogf.d(TAG, "package intent " + intent);
                Slogf.d(TAG, "package uri " + intent.getData());
            }
            if (packageName == null || packageName.isEmpty()) {
                return;
            }
            int uid = intent.getIntExtra(Intent.EXTRA_UID, -1);
            if (uid == -1) {
                Slogf.w(TAG, "uid not set in intent for package change: %s", intent);
                return;
            }
            int userId = UserHandle.getUserHandleForUid(uid).getIdentifier();
            if (userId == USER_NULL) {
                Slogf.w(TAG, "USER_NULL userId from intent for package change: %s", intent);
                return;
            }
            long stamp = mConfigLock.writeLock();
            try {
                if (Intent.ACTION_PACKAGE_REMOVED.equals(intent.getAction())) {
                    if (intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) {
                        // Package is being updated, not uninstalled; preserve user config.
                        return;
                    }
                    removeCachedRequiresDisplayCompatLocked(packageName, userId);
                    if (mConfig.removePackageForUser(packageName, userId)) {
                        updateSettingSecureStorageIfNeeded();
                    }
                } else {
                    updateStateOfPackageForUserLocked(packageName, userId);
                }
            } catch (PackageManager.NameNotFoundException e) {
                Slogf.w(TAG, "Package %s not found", packageName);
            } finally {
                mConfigLock.unlockWrite(stamp);
            }
        }
    };

    // @GuardedBy("mConfigLock")
    // TODO(b/343755550): add back when error-prone supports {@link StampedLock}
    @NonNull
    private final SparseIntArray mPackageUidToLastLaunchedActivityDisplayIdMap;

    public CarDisplayCompatScaleProvider(Context context) {
        this(context, new CarDisplayCompatHelper(context), new CarDisplayCompatConfig(),
                new SparseIntArray());
    }

    @VisibleForTesting
    CarDisplayCompatScaleProvider(Context context, CarDisplayCompatHelper helper,
            @NonNull CarDisplayCompatConfig config, @NonNull SparseIntArray packageToDisplayMap) {
        mContext = context;
        mPackageManager = context.getPackageManager();
        mAtms = (ActivityTaskManagerService) ActivityTaskManager.getService();
        mDisplayCompatHelper = helper;
        mConfig = config;
        mPackageUidToLastLaunchedActivityDisplayIdMap = packageToDisplayMap;
    }

    /**
     * Registers {@link CarDisplayCompatScaleProvider} with {@link ActivityTaskManagerService}
     */
    public void init() {
        if (!Flags.displayCompatibility()) {
            Slogf.i(TAG, "Flag %s is not enabled", Flags.FLAG_DISPLAY_COMPATIBILITY);
            return;
        }
        if (mPackageManager != null
                && mPackageManager.hasSystemFeature(FEATURE_CAR_DISPLAY_COMPATIBILITY)) {
            if (mAtms != null) {
                mAtms.registerCompatScaleProvider(COMPAT_SCALE_MODE_PRODUCT, this);
                Slogf.i(TAG, "registered Car service as a CompatScaleProvider.");
            }

            initConfig();

            // TODO(b/329898692): can we fix the tests so we don't need this?
            if (mContext.getMainLooper() == null) {
                // Looper is null during tests.
                return;
            }

            mSettingsContentObserver = new ContentObserver(
                    new Handler(mContext.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange, Collection<Uri> uris,
                        int flags, UserHandle user) {
                    super.onChange(selfChange, uris, flags, user);
                    if (selfChange || !UserHandle.SYSTEM.equals(user)) {
                        return;
                    }
                    long stamp = mConfigLock.writeLock();
                    try {
                        initLocalConfigFromSettingsLocked();
                    } finally {
                        mConfigLock.unlockWrite(stamp);
                    }
                }
            };
            Uri keyUri = Settings.Secure.getUriFor(DISPLAYCOMPAT_SETTINGS_SECURE_KEY);
            mContext.getContentResolver().registerContentObserverAsUser(keyUri,
                    /*notifyForDescendants*/ true,
                    mSettingsContentObserver, UserHandle.SYSTEM);

            IntentFilter filter = new IntentFilter();
            filter.addAction(Intent.ACTION_PACKAGE_ADDED);
            filter.addAction(Intent.ACTION_PACKAGE_CHANGED);
            filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
            filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            filter.addDataScheme(DATA_SCHEME_PACKAGE);
            mContext.registerReceiver(mPackageChangeReceiver, filter);
        }
    }

    @Nullable
    @Override
    public CompatScale getCompatScale(@NonNull String packageName, int uid) {
        CompatScaleWrapper wrapper = getCompatScaleForUser(packageName,
                UserHandle.getUserId(uid));
        return wrapper == null ? null : new CompatScale(wrapper.getScaleFactor(),
                wrapper.getDensityScaleFactor(), wrapper.getOverrideDensityDisplayIds());
    }

    @Nullable
    public CompatScaleWrapper getCompatScaleForUser(@NonNull String packageName,
            @UserIdInt int userId) {
        if (!Flags.displayCompatibility()) {
            return null;
        }
        if (mPackageManager != null
                && !mPackageManager.hasSystemFeature(FEATURE_CAR_DISPLAY_COMPATIBILITY)) {
            return null;
        }

        long stamp = mConfigLock.readLock();
        int displayId;
        CompatScaleWrapper compatScale;
        try {
            displayId = getPackageDisplayIdAsUserLocked(packageName, userId);
            compatScale = getCompatScaleForPackageAsUserLocked(displayId, packageName, userId);
        } finally {
            mConfigLock.unlockRead(stamp);
        }

        float compatModeScalingFactor = mDisplayCompatHelper
                .getCompatModeScalingFactor(packageName, UserHandle.of(userId));
        if (compatModeScalingFactor == DEFAULT_SCALE) {
            Slogf.i(TAG, "Returning CompatScale %s for package %s", compatScale, packageName);
            return compatScale;
        }
        // This shouldn't happen outside of CTS, because CompatModeChanges has higher
        // priority and will already return a scale.
        // See {@code com.android.server.wm.CompatModePackage#getCompatScale} for details.
        if (compatScale != null) {
            CompatScaleWrapper res = new CompatScaleWrapper(compatModeScalingFactor,
                    compatModeScalingFactor * compatScale.getDensityScaleFactor(),
                    /* overrideDensityDisplayIds= */ new int[]{displayId});
            Slogf.i(TAG, "Returning CompatScale %s for package %s", res, packageName);
            return res;
        }
        Slogf.i(TAG, "Returning CompatScale %s for package %s", compatScale, packageName);
        return compatScale;
    }

    @Nullable
    @Override
    public ActivityInterceptorCallback.ActivityInterceptResult onInterceptActivityLaunch(
            @NonNull ActivityInterceptorCallback.ActivityInterceptorInfo info) {
        if (info.getActivityInfo() == null || info.getActivityInfo().applicationInfo == null) {
            return null;
        }

        int applicationUid = info.getActivityInfo().applicationInfo.uid;
        int displayId = info.getCheckedOptions() != null
                ? info.getCheckedOptions().getLaunchDisplayId()
                : INVALID_DISPLAY;

        if (applicationUid == -1) {
            return null;
        }

        if (displayId == INVALID_DISPLAY) {
            displayId = DEFAULT_DISPLAY;
            long stamp = mConfigLock.readLock();
            try {
                displayId = mPackageUidToLastLaunchedActivityDisplayIdMap
                        .get(applicationUid, displayId);
            } finally {
                mConfigLock.unlockRead(stamp);
            }
        }
        long stamp = mConfigLock.writeLock();
        try {
            mPackageUidToLastLaunchedActivityDisplayIdMap
                    .put(applicationUid, displayId);
        } finally {
            mConfigLock.unlockWrite(stamp);
        }
        return null;
    }

    public boolean requiresDisplayCompat(@NonNull String packageName, @UserIdInt int userId) {
        if (mPackageManager != null
                && !mPackageManager.hasSystemFeature(FEATURE_CAR_DISPLAY_COMPATIBILITY)) {
            Slogf.d(TAG, "Feature %s is not available", FEATURE_CAR_DISPLAY_COMPATIBILITY);
            return false;
        }
        long stamp = mConfigLock.readLock();
        Boolean res;
        try {
            res = getCachedRequiresDisplayCompatLocked(packageName, userId);
        } finally {
            mConfigLock.unlockRead(stamp);
        }
        if (res != null) {
            if (isDebugLoggable()) {
                Slogf.d(TAG, "Package %s is cached %b", packageName, res.booleanValue());
            }
            return res.booleanValue();
        } else {
            stamp = mConfigLock.writeLock();
            try {
                return updateStateOfPackageForUserLocked(packageName, userId);
            } catch (PackageManager.NameNotFoundException e) {
                // This shouldn't be the case if the user requesting the package is the same as
                // the user launching the app.
                throw new ServiceSpecificException(ERROR_CODE_NO_PACKAGE, e.getMessage());
            } finally {
                mConfigLock.unlockWrite(stamp);
            }
        }
    }

    /**
     * Returns the density scale factor for a given package, user, and display.
     *
     * @param packageName The name of the package.
     * @param userId The ID of the user.
     * @param displayId The ID of the display.
     * @return The density scale factor.
     */
    public float getDensityScaleFactor(@NonNull String packageName, @UserIdInt int userId,
            int displayId) {
        long stamp = mConfigLock.readLock();
        CompatScaleWrapper compatScale;
        try {
            compatScale = getCompatScaleForPackageAsUserLocked(displayId, packageName, userId);
        } finally {
            mConfigLock.unlockRead(stamp);
        }

        float compatModeScalingFactor = mDisplayCompatHelper
                .getCompatModeScalingFactor(packageName, UserHandle.of(userId));
        if (compatModeScalingFactor == DEFAULT_SCALE && compatScale != null) {
            return compatScale.getDensityScaleFactor();
        }
        return DEFAULT_SCALE;
    }

    /**
     * Sets the density scale factor for a given package, user, and display.
     *
     * @param packageName The name of the package.
     * @param userId The ID of the user.
     * @param displayId The ID of the display.
     * @param densityScaleFactor The density scale factor to set.
     */
    public void setDensityScaleFactor(@NonNull String packageName, @UserIdInt int userId,
            int displayId, float densityScaleFactor) {
        long stamp = mConfigLock.writeLock();
        try {
            setCompatScaleForPackageAsUserLocked(displayId, packageName, userId,
                    densityScaleFactor);
        } finally {
            mConfigLock.unlockWrite(stamp);
        }
    }

    /** Notifies user switching. */
    public void handleCurrentUserSwitching(UserHandle newUser) {
        if (!Flags.displayCompatibility() || (mPackageManager != null
                && !mPackageManager.hasSystemFeature(FEATURE_CAR_DISPLAY_COMPATIBILITY))) {
            return;
        }
        if (newUser.getIdentifier() == USER_NULL) {
            return;
        }
        long stamp = mConfigLock.writeLock();
        try {
            initLocalConfigAndSettingsForAllInstalledPackagesLocked(newUser.getIdentifier());
        } finally {
            mConfigLock.unlockWrite(stamp);
        }
    }

    /**
     * Dump {@code CarDisplayCompatScaleProvider#mConfig}
     */
    public void dump(IndentingPrintWriter writer) {
        writer.println(TAG);
        writer.increaseIndent();
        writer.println("DisplayCompat Config:");
        writer.increaseIndent();
        long stamp = mConfigLock.writeLock();
        try {
            if (mConfig != null) {
                writer.println(mConfig.dump());
            }
        } finally {
            mConfigLock.unlockWrite(stamp);
        }
        writer.decreaseIndent();
        writer.decreaseIndent();
    }

    private void initConfig() {
        if (!Flags.displayCompatibility() || (mPackageManager != null
                && !mPackageManager.hasSystemFeature(FEATURE_CAR_DISPLAY_COMPATIBILITY))) {
            return;
        }
        long stamp = mConfigLock.writeLock();
        try {
            if (!initLocalConfigFromSettingsLocked()) {
                initLocalConfigAndSettingsFromConfigFileLocked();
            }
        } finally {
            mConfigLock.unlockWrite(stamp);
        }
    }

    // @GuardedBy("mConfigLock")
    // TODO(b/343755550): add back when error-prone supports {@link StampedLock}
    private int getPackageDisplayIdAsUserLocked(@NonNull String packageName,
            @UserIdInt int userId) {
        int displayId = mDisplayCompatHelper != null
                ? mDisplayCompatHelper.getMainDisplayAssignedToUser(userId) : INVALID_DISPLAY;
        if (displayId == INVALID_DISPLAY) {
            displayId = DEFAULT_DISPLAY;
        }
        UserHandle user = UserHandle.of(userId);
        try {
            ApplicationInfoFlags appFlags = ApplicationInfoFlags.of(
                    MATCH_DIRECT_BOOT_AWARE | MATCH_DIRECT_BOOT_UNAWARE);
            ApplicationInfo applicationInfo = mPackageManager
                    .getApplicationInfoAsUser(packageName, appFlags, user);
            if (applicationInfo != null) {
                // TODO(b/331089039): {@link Activity} should start on the display of the
                // calling package if {@code ActivityOptions#launchDisplayId} is set to
                // {@link INVALID_DISPLAY}. Therefore, the display will be set to
                // {@link DEFAULT_DISPLAY} if the calling package's display isn't available in
                // the cache.
                displayId = mPackageUidToLastLaunchedActivityDisplayIdMap
                        .get(applicationInfo.uid, displayId);
            }
        } catch (PackageManager.NameNotFoundException e) {
            // This shouldn't be the case if the user requesting the package is the same as
            // the user launching the app.
            Slogf.w(TAG, "Package %s for user %d not found", packageName, userId);
        }
        return displayId;
    }

    // @GuardedBy("mConfigLock")
    // TODO(b/343755550): add back when error-prone supports {@link StampedLock}
    private void initLocalConfigAndSettingsForAllInstalledPackagesLocked(@UserIdInt int userId) {
        if (mDisplayCompatHelper == null) {
            return;
        }
        ApplicationInfoFlags appFlags = ApplicationInfoFlags.of(
                GET_META_DATA | MATCH_DIRECT_BOOT_AWARE | MATCH_DIRECT_BOOT_UNAWARE);
        List<ApplicationInfo> allPackagesForUser =
                mDisplayCompatHelper.getInstalledApplicationsAsUser(appFlags, userId);
        for (int i = 0; i < allPackagesForUser.size(); i++) {
            ApplicationInfo appInfo = allPackagesForUser.get(i);
            try {
                updateStateOfPackageForUserLocked(appInfo.packageName, userId);
            } catch (PackageManager.NameNotFoundException e) {
                Slogf.w(TAG, "Package %s for user %d not found", appInfo.packageName, userId);
            }
        }
    }

    // @GuardedBy("mConfigLock")
    // TODO(b/343755550): add back when error-prone supports {@link StampedLock}
    private boolean updateStateOfPackageForUserLocked(@NonNull String packageName,
            @UserIdInt int userId) throws PackageManager.NameNotFoundException {
        int displayId = getPackageDisplayIdAsUserLocked(packageName, userId);
        CarDisplayCompatConfig.Key key =
                new CarDisplayCompatConfig.Key(displayId, packageName, userId);

        // Try to get the scale factor for the specific user and package
        float scaleFactor = mConfig.getScaleFactor(key, NO_SCALE);
        boolean hasConfig = (scaleFactor != NO_SCALE);

        // Check if display compatibility is required
        boolean requiresCompat = requiresDisplayCompatNotCachedLocked(packageName, userId);

        // If no config was found earlier and compatibility is required, apply default scale
        if (!hasConfig && requiresCompat) {
            scaleFactor = getPackageScaleFactor(key, packageName, userId);
            mConfig.setScaleFactor(key, scaleFactor);
        }

        Boolean cachedValue = getCachedRequiresDisplayCompatLocked(packageName, userId);
        if (cachedValue == null || cachedValue != requiresCompat) {
            setCachedRequiresDisplayCompatLocked(packageName, userId, requiresCompat);
        }

        updateSettingSecureStorageIfNeeded();

        return requiresCompat;
    }

    // @GuardedBy("mConfigLock")
    // TODO(b/343755550): add back when error-prone supports {@link StampedLock}
    private boolean requiresDisplayCompatNotCachedLocked(@NonNull String packageName,
            @UserIdInt int userId) throws PackageManager.NameNotFoundException {
        UserHandle userHandle = UserHandle.of(userId);
        ApplicationInfoFlags appFlags = ApplicationInfoFlags.of(
                GET_META_DATA | MATCH_DIRECT_BOOT_AWARE | MATCH_DIRECT_BOOT_UNAWARE);
        ApplicationInfo applicationInfo = mPackageManager
                .getApplicationInfoAsUser(packageName, appFlags, userHandle);

        // application has {@code FEATURE_CAR_DISPLAY_COMPATIBILITY} metadata
        if (applicationInfo != null && applicationInfo.metaData != null
                && applicationInfo.metaData.containsKey(FEATURE_CAR_DISPLAY_COMPATIBILITY)) {
            if (isDebugLoggable()) {
                Slogf.d(TAG, "Package %s has %s metadata", packageName,
                        FEATURE_CAR_DISPLAY_COMPATIBILITY);
            }
            return applicationInfo.metaData.getBoolean(FEATURE_CAR_DISPLAY_COMPATIBILITY);
        }

        PackageInfoFlags pkgFlags = PackageInfoFlags
                .of(GET_CONFIGURATIONS | GET_ACTIVITIES | GET_META_DATA
                        | MATCH_DIRECT_BOOT_AWARE | MATCH_DIRECT_BOOT_UNAWARE);
        PackageInfo pkgInfo = mDisplayCompatHelper
                .getPackageInfoAsUser(packageName, pkgFlags, userId);

        // Opt out if has {@code FEATURE_AUTOMOTIVE}
        if (pkgInfo != null && pkgInfo.reqFeatures != null) {
            FeatureInfo[] features = pkgInfo.reqFeatures;
            for (FeatureInfo feature : features) {
                if (FEATURE_AUTOMOTIVE.equals(feature.name)) {
                    boolean required = ((feature.flags & FLAG_REQUIRED) != 0);
                    if (isDebugLoggable()) {
                        Slogf.d(TAG, "Package %s has %s %b",
                                packageName, FEATURE_AUTOMOTIVE, required);
                    }
                    return false;
                }
            }
        }

        // Opt out if has no activities
        if (pkgInfo == null || pkgInfo.activities == null) {
            if (isDebugLoggable()) {
                Slogf.d(TAG, "Package %s has no Activity", packageName);
            }
            return false;
        }

        if (applicationInfo != null) {
            // Opt out if it's a privileged package
            if (applicationInfo.isPrivilegedApp()) {
                if (isDebugLoggable()) {
                    Slogf.d(TAG, "Package %s isPrivileged", packageName);
                }
                return false;
            }

            // Opt out if it's a system package
            if ((applicationInfo.flags & FLAG_SYSTEM) != 0) {
                if (isDebugLoggable()) {
                    Slogf.d(TAG, "Package %s has FLAG_SYSTEM", packageName);
                }
                return false;
            }
        }

        // Opt out if package has platform signature
        if (mPackageManager.checkSignatures(PLATFORM_PACKAGE_NAME, packageName)
                == SIGNATURE_MATCH) {
            if (isDebugLoggable()) {
                Slogf.d(TAG, "Package %s is platform signed", packageName);
            }
            return false;
        }

        // Opt in by default
        return true;
    }

    private float getPackageScaleFactor(CarDisplayCompatConfig.Key key, String packageName,
            int userId) {
        // First try the global package config for the given user
        key.mPackageName = ANY_PACKAGE;
        float scaleFactor = mConfig.getScaleFactor(key, NO_SCALE);
        // Re-apply package name
        key.mPackageName = packageName;

        if (scaleFactor != NO_SCALE) {
            return scaleFactor;
        }

        // Next try to get the global user config for the package
        key.mUserId = UserHandle.ALL.getIdentifier();
        scaleFactor = mConfig.getScaleFactor(key, NO_SCALE);
        // Re-apply the user-specific config
        key.mUserId = userId;

        if (scaleFactor != NO_SCALE) {
            return scaleFactor;
        }

        // Check global package and global user config
        key.mUserId = UserHandle.ALL.getIdentifier();
        key.mPackageName = ANY_PACKAGE; // Default package
        scaleFactor = mConfig.getScaleFactor(key, DEFAULT_SCALE);

        // Reapply specific package and user values
        key.mPackageName = packageName;
        key.mUserId = userId;

        return scaleFactor;
    }

    /**
     * @return {@code true} if local config and settings is successfully updated, false otherwise.
     */
    // @GuardedBy("mConfigLock")
    // TODO(b/343755550): add back when error-prone supports {@link StampedLock}
    private boolean initLocalConfigAndSettingsFromConfigFileLocked() {
        // read the default config from device if user settings is not available.
        try (InputStream in = openReadConfigFile()) {
            mConfig.populate(in);
            if (mDisplayCompatHelper != null) {
                mDisplayCompatHelper.putStringForUser(mContext.getContentResolver(),
                        DISPLAYCOMPAT_SETTINGS_SECURE_KEY, mConfig.dump(),
                        UserHandle.SYSTEM.getIdentifier());
            }
            return true;
        } catch (XmlPullParserException | IOException | SecurityException e) {
            Slogf.e(TAG, "read config failed from device " + getConfigFile(), e);
        }
        return false;
    }

    /**
     * @return {@code true} if settings exists and is successfully populated into the local config,
     * false otherwise.
     */
    // @GuardedBy("mConfigLock")
    // TODO(b/343755550): add back when error-prone supports {@link StampedLock}
    private boolean initLocalConfigFromSettingsLocked() {
        // Read the config and populate the in memory cache
        if (mDisplayCompatHelper == null) {
            return false;
        }
        String configString = mDisplayCompatHelper.getStringForUser(
                mContext.getContentResolver(), DISPLAYCOMPAT_SETTINGS_SECURE_KEY,
                UserHandle.SYSTEM.getIdentifier());
        if (configString == null) {
            return false;
        }
        try (InputStream in = new ByteArrayInputStream(configString.getBytes())) {
            mConfig.populate(in);
            return true;
        } catch (XmlPullParserException | IOException | SecurityException e) {
            Slogf.e(TAG, "read config failed from Settings.Secure", e);
        }
        return false;
    }

    // @GuardedBy("mConfigLock")
    // TODO(b/343755550): add back when error-prone supports {@link StampedLock}
    @Nullable
    private CompatScaleWrapper getCompatScaleForPackageAsUserLocked(int displayId,
            @NonNull String packageName, @UserIdInt int userId) {
        CarDisplayCompatConfig.Key key =
                new CarDisplayCompatConfig.Key(displayId, packageName, userId);
        float scaleFactor = mConfig.getScaleFactor(key, NO_SCALE);
        if (scaleFactor != NO_SCALE) {
            return new CompatScaleWrapper(DEFAULT_SCALE, abs(scaleFactor),
                    /* overrideDensityDisplayIds= */ new int[]{displayId});
        }

        return null;
    }

    // @GuardedBy("mConfigLock")
    // TODO(b/343755550): add back when error-prone supports {@link StampedLock}
    private void setCompatScaleForPackageAsUserLocked(int displayId,
            @NonNull String packageName, @UserIdInt int userId, float scaleFactor) {
        CarDisplayCompatConfig.Key key =
                new CarDisplayCompatConfig.Key(displayId, packageName, userId);
        mConfig.setScaleFactor(key, scaleFactor);
        updateSettingSecureStorageIfNeeded();
    }

    private void updateSettingSecureStorageIfNeeded() {
        if (mConfig != null && mDisplayCompatHelper != null) {
            String configDump = mConfig.dump();
            if (!configDump.equals(mLastConfigDump)) {
                mDisplayCompatHelper.putStringForUser(mContext.getContentResolver(),
                        DISPLAYCOMPAT_SETTINGS_SECURE_KEY, configDump,
                        UserHandle.SYSTEM.getIdentifier());
                mLastConfigDump = configDump;
            }
        }
    }

    @NonNull
    private static AtomicFile getConfigFile() {
        File configFile = new File(Environment.getProductDirectory(), CONFIG_PATH);
        return new AtomicFile(configFile);
    }

    /** This method is needed to be overwritten to provide a test InputStream for the config */
    @VisibleForTesting
    @NonNull
    InputStream openReadConfigFile() throws FileNotFoundException {
        return getConfigFile().openRead();
    }

    private static boolean isDebugLoggable() {
        return Slogf.isLoggable(TAG, Log.DEBUG);
    }

    // @GuardedBy("mConfigLock")
    // TODO(b/343755550): add back when error-prone supports {@link StampedLock}
    @Nullable
    private Boolean getCachedRequiresDisplayCompatLocked(@NonNull String packageName,
            @UserIdInt int userId) {
        ArrayMap<String, Boolean> userMap = mRequiresDisplayCompatCache.get(userId);
        return userMap != null ? userMap.get(packageName) : null;
    }

    // @GuardedBy("mConfigLock")
    // TODO(b/343755550): add back when error-prone supports {@link StampedLock}
    private void setCachedRequiresDisplayCompatLocked(@NonNull String packageName,
            @UserIdInt int userId, boolean value) {
        ArrayMap<String, Boolean> userMap = mRequiresDisplayCompatCache.get(userId);
        if (userMap == null) {
            userMap = new ArrayMap<>();
            mRequiresDisplayCompatCache.put(userId, userMap);
        }
        userMap.put(packageName, value);
    }

    // @GuardedBy("mConfigLock")
    // TODO(b/343755550): add back when error-prone supports {@link StampedLock}
    private void removeCachedRequiresDisplayCompatLocked(@NonNull String packageName,
            @UserIdInt int userId) {
        ArrayMap<String, Boolean> userMap = mRequiresDisplayCompatCache.get(userId);
        if (userMap != null) {
            userMap.remove(packageName);
        }
    }
}
