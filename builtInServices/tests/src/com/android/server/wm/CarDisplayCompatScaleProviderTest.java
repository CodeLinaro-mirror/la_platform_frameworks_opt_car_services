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

import static android.car.feature.Flags.FLAG_DISPLAY_COMPATIBILITY;
import static android.content.ContentResolver.NOTIFY_INSERT;
import static android.content.pm.ApplicationInfo.FLAG_SYSTEM;
import static android.content.pm.FeatureInfo.FLAG_REQUIRED;
import static android.content.pm.PackageManager.FEATURE_AUTOMOTIVE;
import static android.content.pm.PackageManager.SIGNATURE_MATCH;
import static android.content.pm.PackageManager.SIGNATURE_NO_MATCH;
import static android.view.Display.DEFAULT_DISPLAY;
import static android.view.Display.INVALID_DISPLAY;

import android.app.ActivityTaskManager;
import com.android.dx.mockito.inline.extended.ExtendedMockito;
import static com.android.dx.mockito.inline.extended.ExtendedMockito.mockitoSession;
import static com.android.server.wm.CarDisplayCompatConfig.ANY_PACKAGE;
import static com.android.server.wm.CarDisplayCompatConfig.DEFAULT_SCALE;
import static com.android.server.wm.CarDisplayCompatScaleProvider.DATA_SCHEME_PACKAGE;
import static com.android.server.wm.CarDisplayCompatScaleProvider.DISPLAYCOMPAT_SETTINGS_SECURE_KEY;
import static com.android.server.wm.CarDisplayCompatScaleProvider.FEATURE_CAR_DISPLAY_COMPATIBILITY;
import static com.android.server.wm.CarDisplayCompatScaleProvider.NO_SCALE;
import static com.android.server.wm.CarDisplayCompatScaleProvider.PLATFORM_PACKAGE_NAME;

import static com.google.common.truth.Truth.assertThat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.app.ActivityOptions;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.FeatureInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.PackageManager.ApplicationInfoFlags;
import android.content.pm.PackageManager.NameNotFoundException;
import android.content.pm.PackageManager.PackageInfoFlags;
import android.content.res.CompatScaleWrapper;
import android.net.Uri;
import android.os.Bundle;
import android.os.Looper;
import android.os.UserHandle;
import android.platform.test.annotations.EnableFlags;
import android.platform.test.flag.junit.SetFlagsRule;
import android.provider.Settings;
import android.util.SparseIntArray;

import androidx.annotation.NonNull;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.android.internal.util.ArrayUtils;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.MockitoSession;
import org.mockito.quality.Strictness;
import org.xmlpull.v1.XmlPullParserException;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;

@EnableFlags({FLAG_DISPLAY_COMPATIBILITY})
@RunWith(AndroidJUnit4.class)
public class CarDisplayCompatScaleProviderTest {

    private static final int CURRENT_USER = 100;
    private static final int ANOTHER_USER = 120;

    @Rule
    public final SetFlagsRule mSetFlagsRule = new SetFlagsRule();

    private CarDisplayCompatConfig mConfig;
    private SparseIntArray mPackageToDisplayIdMap;
    private MockitoSession mMockingSession;

    @Mock
    private Context mContext;
    @Mock
    private PackageManager mPackageManager;
    @Mock
    private PackageInfo mPackageInfo;
    @Mock
    private ApplicationInfo mApplicationInfo;
    @Mock
    private ApplicationInfo mApplicationInfo2;
    @Mock
    private CarDisplayCompatHelper mInterface;
    @Mock
    private ContentResolver mContentResolver;
    @Mock
    private Looper mMainLooper;
    @Mock
    private ActivityInterceptorCallback.ActivityInterceptorInfo mInfo;

    @Before
    public void setUp() throws XmlPullParserException, IOException, SecurityException {
        mMockingSession = mockitoSession()
                .initMocks(this)
                .mockStatic(ActivityTaskManager.class)
                .strictness(Strictness.LENIENT)
                .startMocking();
        ExtendedMockito.when(ActivityTaskManager.getService()).thenReturn(null);
        when(mContext.getPackageManager()).thenReturn(mPackageManager);
        when(mPackageManager.hasSystemFeature(eq(FEATURE_CAR_DISPLAY_COMPATIBILITY)))
                .thenReturn(true);
        when(mContext.getContentResolver()).thenReturn(mContentResolver);
        when(mContext.getMainLooper()).thenReturn(mMainLooper);

        when(mInterface.getCompatModeScalingFactor(any(String.class), any(UserHandle.class)))
                .thenReturn(DEFAULT_SCALE);
        mConfig = new CarDisplayCompatConfig();
        String emptyConfig = "<config></config>";
        try (InputStream in = new ByteArrayInputStream(emptyConfig.getBytes());) {
            mConfig.populate(in);
        }
        mPackageToDisplayIdMap = new SparseIntArray();


    }

    @After
    public void tearDown() {
        if (mMockingSession != null) {
            mMockingSession.finishMocking();
        }
    }

    @Test
    public void noApplicationInfo_returnsFalse() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(null);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();
    }

    @Test
    public void hasMetaDataDisplayCompat_requiredFalse_returnsFalse()
            throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        mApplicationInfo.metaData = new Bundle();
        mApplicationInfo.metaData.putBoolean(FEATURE_CAR_DISPLAY_COMPATIBILITY, false);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();
    }

    @Test
    public void hasMetaData_notDisplayCompat_returnsTrue()
            throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        mApplicationInfo.metaData = new Bundle();
        mApplicationInfo.metaData.putBoolean("key1", false);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_NO_MATCH);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();
    }

    @Test
    public void hasMetaDataDisplayCompat_requiredTrue_returnsTrue() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        mApplicationInfo.metaData = new Bundle();
        mApplicationInfo.metaData.putBoolean(FEATURE_CAR_DISPLAY_COMPATIBILITY, true);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_NO_MATCH);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();
    }

    @Test
    public void hasFeatureAutomotive_requiredTrue_returnsFalse() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        FeatureInfo[] features = new FeatureInfo[1];
        features[0] = new FeatureInfo();
        features[0].name = FEATURE_AUTOMOTIVE;
        features[0].flags = FLAG_REQUIRED;
        mPackageInfo.reqFeatures = features;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();
    }

    @Test
    public void hasFeatureAutomotive_requiredFalse_returnsFalse() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        FeatureInfo[] features = new FeatureInfo[1];
        features[0] = new FeatureInfo();
        features[0].name = FEATURE_AUTOMOTIVE;
        mPackageInfo.reqFeatures = features;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();
    }

    @Test
    public void hasNoActivities_returnsFalse() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        mPackageInfo.activities = null;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();
    }

    @Test
    public void isPrivileged_returnsFalse() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mApplicationInfo.isPrivilegedApp()).thenReturn(true);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();
    }

    @Test
    public void isSystem_returnsFalse() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        mApplicationInfo.flags = FLAG_SYSTEM;
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();
    }

    @Test
    public void hasPlatformSignature_returnsFalse() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_MATCH);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();
    }

    @Test
    public void requiresDisplayCompat_packageStateIsCached() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();
        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();
        verify(mInterface, times(1)).getPackageInfoAsUser(eq("package1"),
                any(PackageInfoFlags.class), any(int.class));
    }

    @Test
    public void requiresDisplayCompat_scalesForCurrentDisplay() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_NO_MATCH);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);

        CarDisplayCompatConfig.Key key =
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, "package1",
                        CURRENT_USER);
        mConfig.setScaleFactor(key, 0.5f);
        int displayId2 = 2;
        CarDisplayCompatConfig.Key key2 =
                new CarDisplayCompatConfig.Key(displayId2, "package1",
                        CURRENT_USER);
        mConfig.setScaleFactor(key2, 0.5f);

        int appUid = 1;
        mApplicationInfo.uid = appUid;
        mPackageToDisplayIdMap.put(appUid, DEFAULT_DISPLAY);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();
        assertThat(ArrayUtils.contains(impl.getCompatScaleForUser("package1", CURRENT_USER)
                .getOverrideDensityDisplayIds(), DEFAULT_DISPLAY)).isTrue();
        assertThat(ArrayUtils.contains(impl.getCompatScaleForUser("package1", CURRENT_USER)
                .getOverrideDensityDisplayIds(), displayId2)).isFalse();

        mPackageToDisplayIdMap.put(appUid, displayId2);
        assertThat(ArrayUtils.contains(impl.getCompatScaleForUser("package1", CURRENT_USER)
                .getOverrideDensityDisplayIds(), displayId2)).isTrue();
        assertThat(ArrayUtils.contains(impl.getCompatScaleForUser("package1", CURRENT_USER)
                .getOverrideDensityDisplayIds(), DEFAULT_DISPLAY)).isFalse();
    }

    @Test
    public void matchDisplay_scalesPackage() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_NO_MATCH);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);

        CarDisplayCompatConfig.Key key =
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, ANY_PACKAGE,
                        UserHandle.ALL.getIdentifier());
        mConfig.setScaleFactor(key, 0.5f);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();
        assertThat(impl.getCompatScaleForUser("package1", CURRENT_USER).getDensityScaleFactor())
                .isEqualTo(0.5f);
    }

    @Test
    public void matchDisplayPackage_scalesPackage() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_NO_MATCH);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);

        CarDisplayCompatConfig.Key key =
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, "package1",
                        UserHandle.ALL.getIdentifier());
        mConfig.setScaleFactor(key, 0.5f);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();
        assertThat(impl.getCompatScaleForUser("package1", CURRENT_USER).getDensityScaleFactor())
                .isEqualTo(0.5f);
        assertThat(impl.getCompatScaleForUser("package2", CURRENT_USER)).isNull();
    }

    @Test
    public void matchDisplayUser_scalesPackage() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_NO_MATCH);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);


        CarDisplayCompatConfig.Key key =
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, ANY_PACKAGE, CURRENT_USER);
        mConfig.setScaleFactor(key, 0.5f);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();
        assertThat(impl.getCompatScaleForUser("package1", CURRENT_USER).getDensityScaleFactor())
                .isEqualTo(0.5f);
        assertThat(impl.getCompatScaleForUser("package1", ANOTHER_USER)).isNull();
        assertThat(impl.requiresDisplayCompat("package1", ANOTHER_USER)).isTrue();
        assertThat(impl.getCompatScaleForUser("package1", ANOTHER_USER).getDensityScaleFactor())
                        .isEqualTo(1f);
    }

    @Test
    public void matchDisplayPackageUser_scalesPackage() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_NO_MATCH);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();

        when(mInterface.getPackageInfoAsUser(eq("package2"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package2")))
                .thenReturn(SIGNATURE_NO_MATCH);
        when(mPackageManager.getApplicationInfoAsUser(eq("package2"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);

        assertThat(impl.requiresDisplayCompat("package2", 11)).isTrue();

        CarDisplayCompatConfig.Key key =
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, "package1", CURRENT_USER);
        mConfig.setScaleFactor(key, 0.5f);

        assertThat(impl.getCompatScaleForUser("package1", CURRENT_USER).getDensityScaleFactor())
                .isEqualTo(0.5f);
        assertThat(impl.getCompatScaleForUser("package1", ANOTHER_USER)).isNull();
        assertThat(impl.getCompatScaleForUser("package2", CURRENT_USER)).isNull();
    }

    @Test
    public void displayUserPackage_hasHigherPriority_thanDisplayUser()
            throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_NO_MATCH);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);


        CarDisplayCompatConfig.Key key =
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, "package1", CURRENT_USER);
        CarDisplayCompatConfig.Key key1 =
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, ANY_PACKAGE, CURRENT_USER);
        mConfig.setScaleFactor(key, 0.5f);
        mConfig.setScaleFactor(key1, 0.6f);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();
        assertThat(impl.getCompatScaleForUser("package1", CURRENT_USER).getDensityScaleFactor())
                .isEqualTo(0.5f);
    }

    @Test
    public void displayUser_hasHigherPriority_thanDisplayPackage() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_NO_MATCH);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);

        CarDisplayCompatConfig.Key key =
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, ANY_PACKAGE, CURRENT_USER);
        CarDisplayCompatConfig.Key key1 =
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, "package1",
                        UserHandle.ALL.getIdentifier());
        mConfig.setScaleFactor(key, 0.5f);
        mConfig.setScaleFactor(key1, 0.6f);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();
        assertThat(impl.getCompatScaleForUser("package1", CURRENT_USER).getDensityScaleFactor())
                .isEqualTo(0.5f);
    }

    @Test
    public void displayPackage_hasHigherPriority_thanDisplay() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_NO_MATCH);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);


        CarDisplayCompatConfig.Key key =
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, "package1",
                        UserHandle.ALL.getIdentifier());
        CarDisplayCompatConfig.Key key1 =
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, ANY_PACKAGE,
                        UserHandle.ALL.getIdentifier());
        mConfig.setScaleFactor(key, 0.5f);
        mConfig.setScaleFactor(key1, 0.6f);

        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();
        assertThat(impl.getCompatScaleForUser("package1", CURRENT_USER).getDensityScaleFactor())
                .isEqualTo(0.5f);
    }

    @Test
    public void updatingSettings_updatesConfig() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        String userConfigXml = "<config><scale display=\"0\">0.5</scale></config>";
        when(mInterface.getStringForUser(any(ContentResolver.class), any(String.class),
                eq(UserHandle.SYSTEM.getIdentifier()))).thenReturn(userConfigXml);

        Uri keyUri = Settings.Secure.getUriFor(DISPLAYCOMPAT_SETTINGS_SECURE_KEY);
        impl.mSettingsContentObserver.onChange(false, Collections.singletonList(keyUri),
                NOTIFY_INSERT, UserHandle.SYSTEM);

        CarDisplayCompatConfig.Key key =
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, ANY_PACKAGE,
                        UserHandle.ALL.getIdentifier());
        assertThat(mConfig.getScaleFactor(key, NO_SCALE)).isEqualTo(0.5f);
    }

    @Test
    public void packageOptOut_withoutScaling() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();
        CarDisplayCompatConfig.Key key =
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, "package1",
                        UserHandle.ALL.getIdentifier());

        assertThat(mConfig.getScaleFactor(key, NO_SCALE)).isEqualTo(NO_SCALE);
    }

    @Test
    public void packageAdded_updatesConfig() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();

        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_NO_MATCH);

        Intent i = new Intent(Intent.ACTION_PACKAGE_ADDED);
        i.setData(Uri.fromParts(DATA_SCHEME_PACKAGE, "package1", null));
        i.putExtra(Intent.EXTRA_UID, UserHandle.getUid(CURRENT_USER, 12345));
        impl.mPackageChangeReceiver.onReceive(mContext, i);
        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();
    }

    @Test
    public void packageChanged_updatesConfig() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();

        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_NO_MATCH);

        Intent i = new Intent(Intent.ACTION_PACKAGE_CHANGED);
        i.setData(Uri.fromParts(DATA_SCHEME_PACKAGE, "package1", null));
        i.putExtra(Intent.EXTRA_UID, UserHandle.getUid(CURRENT_USER, 12345));
        impl.mPackageChangeReceiver.onReceive(mContext, i);
        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();
    }

    @Test
    public void packageReplaced_updatesConfig() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();

        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_NO_MATCH);

        Intent i = new Intent(Intent.ACTION_PACKAGE_REPLACED);
        i.setData(Uri.fromParts(DATA_SCHEME_PACKAGE, "package1", null));
        i.putExtra(Intent.EXTRA_UID, UserHandle.getUid(CURRENT_USER, 12345));
        impl.mPackageChangeReceiver.onReceive(mContext, i);
        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();
    }

    @Test
    public void packageRemoved_updatesConfig() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq("package1")))
                .thenReturn(SIGNATURE_NO_MATCH);

        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(null);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(null);
        Intent i = new Intent(Intent.ACTION_PACKAGE_REMOVED);
        i.setData(Uri.fromParts(DATA_SCHEME_PACKAGE, "package1", null));
        i.putExtra(Intent.EXTRA_UID, UserHandle.getUid(CURRENT_USER, 12345));
        impl.mPackageChangeReceiver.onReceive(mContext, i);
        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isFalse();
    }

    private void setupMockPackage(String packageName) throws NameNotFoundException {
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq(packageName), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.getApplicationInfoAsUser(eq(packageName),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq(packageName)))
                .thenReturn(SIGNATURE_NO_MATCH);
    }

    @Test
    public void packageRemoved_isReplacing_doesNotUpdateConfig() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        setupMockPackage("package1");

        // Call requiresDisplayCompat to cache the value
        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();

        // Set a scale factor to verify it's not removed
        impl.setDensityScaleFactor("package1", CURRENT_USER, DEFAULT_DISPLAY, 0.8f);

        // Mock package manager to return null, simulating package removal
        when(mInterface.getPackageInfoAsUser(eq("package1"), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(null);
        when(mPackageManager.getApplicationInfoAsUser(eq("package1"),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(null);

        Intent i = new Intent(Intent.ACTION_PACKAGE_REMOVED);
        i.setData(Uri.fromParts(DATA_SCHEME_PACKAGE, "package1", null));
        i.putExtra(Intent.EXTRA_UID, UserHandle.getUid(CURRENT_USER, 12345));
        // Set EXTRA_REPLACING to true to simulate an app update
        i.putExtra(Intent.EXTRA_REPLACING, true);

        clearInvocations(mInterface);
        impl.mPackageChangeReceiver.onReceive(mContext, i);

        // Verify that the cached value is still present
        assertThat(impl.requiresDisplayCompat("package1", CURRENT_USER)).isTrue();
        // Verify that the scale factor is still present
        assertThat(
                impl.getDensityScaleFactor("package1", CURRENT_USER, DEFAULT_DISPLAY))
                .isEqualTo(0.8f);
        // Verify that settings were not updated
        verify(mInterface, never()).putStringForUser(any(ContentResolver.class), anyString(),
                anyString(), anyInt());
    }

    @Test
    public void packageAdded_userNull_doesNotUpdateConfig() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        Intent i = new Intent(Intent.ACTION_PACKAGE_ADDED);
        i.setData(Uri.fromParts(DATA_SCHEME_PACKAGE, "package1", null));

        clearInvocations(mInterface);
        impl.mPackageChangeReceiver.onReceive(mContext, i);

        verify(mInterface, never()).putStringForUser(any(ContentResolver.class), anyString(),
                anyString(), anyInt());
    }

    @Test
    public void packageRemoved_userNull_doesNotUpdateConfig() throws NameNotFoundException {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        Intent i = new Intent(Intent.ACTION_PACKAGE_REMOVED);
        i.setData(Uri.fromParts(DATA_SCHEME_PACKAGE, "package1", null));

        clearInvocations(mInterface);
        impl.mPackageChangeReceiver.onReceive(mContext, i);

        verify(mInterface, never()).putStringForUser(any(ContentResolver.class), anyString(),
                anyString(), anyInt());
    }

    @Test
    public void configWithDisplayValue_getCompatScaleReturnsDisplayDefault_optInPkg()
            throws NameNotFoundException {
        String pkg1Name = "package1";
        mApplicationInfo.packageName = pkg1Name;
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq(pkg1Name)))
                .thenReturn(SIGNATURE_NO_MATCH);
        when(mPackageManager.getApplicationInfoAsUser(eq(pkg1Name),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);
        when(mApplicationInfo.isPrivilegedApp()).thenReturn(false);
        when(mInterface.getPackageInfoAsUser(eq(pkg1Name), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        ArrayList<ApplicationInfo> installedApplications = new ArrayList<>();
        installedApplications.add(mApplicationInfo);
        when(mInterface.getInstalledApplicationsAsUser(any(ApplicationInfoFlags.class), anyInt()))
                .thenReturn(installedApplications);

        CarDisplayCompatScaleProvider impl = createScaleProvider(
                "<config><scale display=\"0\">0.7</scale></config>");
        CompatScaleWrapper result = impl.getCompatScaleForUser(pkg1Name, CURRENT_USER);

        assertThat(result.getDensityScaleFactor()).isEqualTo(0.7f);
    }

    @Test
    public void configWithDisplayValue_getCompatScaleDoesNotReturnsDisplayDefault_systemPkg()
            throws NameNotFoundException {
        String pkg1Name = "package1";
        mApplicationInfo.packageName = pkg1Name;
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq(pkg1Name)))
                .thenReturn(SIGNATURE_NO_MATCH);
        when(mPackageManager.getApplicationInfoAsUser(eq(pkg1Name),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);
        when(mApplicationInfo.isPrivilegedApp()).thenReturn(true);
        when(mInterface.getPackageInfoAsUser(eq(pkg1Name), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        ArrayList<ApplicationInfo> installedApplications = new ArrayList<>();
        installedApplications.add(mApplicationInfo);
        when(mInterface.getInstalledApplicationsAsUser(any(ApplicationInfoFlags.class), anyInt()))
                .thenReturn(installedApplications);

        CarDisplayCompatScaleProvider impl = createScaleProvider(
                "<config><scale display=\"0\">0.7</scale></config>");
        impl.requiresDisplayCompat(pkg1Name, CURRENT_USER);
        CompatScaleWrapper result = impl.getCompatScaleForUser(pkg1Name, CURRENT_USER);

        assertThat(result).isNull();
    }

    @Test
    public void configWithDisplayUserPackageValue_getCompatScaleReturnsValueInFile_optInPkg()
            throws NameNotFoundException {
        String pkg1Name = "package1";
        String pkg2Name = "package2";
        float pkg1ScaleInFile = 0.5f;
        float displayDefaultScaleInFile = 0.7f;
        mApplicationInfo.packageName = pkg1Name;
        mApplicationInfo2.packageName = pkg2Name;
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mInterface.getPackageInfoAsUser(eq(pkg1Name), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mInterface.getPackageInfoAsUser(eq(pkg2Name), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq(pkg1Name)))
                .thenReturn(SIGNATURE_NO_MATCH);
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq(pkg2Name)))
                .thenReturn(SIGNATURE_NO_MATCH);
        when(mPackageManager.getApplicationInfoAsUser(eq(pkg1Name),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);
        when(mPackageManager.getApplicationInfoAsUser(eq(pkg2Name),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo2);
        when(mApplicationInfo.isPrivilegedApp()).thenReturn(false);
        when(mApplicationInfo2.isPrivilegedApp()).thenReturn(false);
        ArrayList<ApplicationInfo> installedApplications = new ArrayList<>();
        installedApplications.add(mApplicationInfo);
        installedApplications.add(mApplicationInfo2);
        when(mInterface.getInstalledApplicationsAsUser(any(ApplicationInfoFlags.class), anyInt()))
                .thenReturn(installedApplications);

        CarDisplayCompatScaleProvider impl = createScaleProvider("<config>"
                + "<scale display=\"0\" userId=\"" + CURRENT_USER
                + "\" packageName=\"" + pkg1Name + "\">" + pkg1ScaleInFile
                + "</scale>"
                + "<scale display=\"0\">" + displayDefaultScaleInFile + "</scale>"
                + "</config>");
        CompatScaleWrapper resultPkg1 = impl.getCompatScaleForUser(pkg1Name, CURRENT_USER);
        CompatScaleWrapper resultPkg2 = impl.getCompatScaleForUser(pkg2Name, CURRENT_USER);

        assertThat(resultPkg1.getDensityScaleFactor()).isEqualTo(pkg1ScaleInFile);
        assertThat(resultPkg2.getDensityScaleFactor()).isEqualTo(displayDefaultScaleInFile);
    }

    @Test
    public void onInterceptActivityLaunch_newDisplayId_isAddedToMap() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        int displayId = 20;
        int appUid = 12345;
        ActivityInfo activityInfo = new ActivityInfo();
        activityInfo.applicationInfo = new ApplicationInfo();
        activityInfo.applicationInfo.uid = appUid;
        ActivityOptions activityOptions = ActivityOptions.makeBasic();
        activityOptions.setLaunchDisplayId(displayId);
        when(mInfo.getActivityInfo()).thenReturn(activityInfo);
        when(mInfo.getCheckedOptions()).thenReturn(activityOptions);

        impl.onInterceptActivityLaunch(mInfo);

        assertThat(mPackageToDisplayIdMap.get(appUid)).isEqualTo(displayId);
    }

    @Test
    public void testUserConfig_persistsAfterReboot() throws NameNotFoundException {
        String packageName = "com.example.app";
        float userScale = 0.5f;
        CarDisplayCompatConfig config1 = new CarDisplayCompatConfig();
        CarDisplayCompatConfig config2 = new CarDisplayCompatConfig();
        AtomicReference<String> systemUserSettingsStore = new AtomicReference<>();
        AtomicReference<String> currentUserSettingsStore = new AtomicReference<>();
        when(mInterface.putStringForUser(any(ContentResolver.class),
                eq(DISPLAYCOMPAT_SETTINGS_SECURE_KEY), any(String.class),
                eq(UserHandle.SYSTEM.getIdentifier())))
                .thenAnswer(invocation -> {
                    String value = invocation.getArgument(2);
                    systemUserSettingsStore.set(value);
                    return true;
                });
        when(mInterface.getStringForUser(any(ContentResolver.class),
                eq(DISPLAYCOMPAT_SETTINGS_SECURE_KEY),
                eq(UserHandle.SYSTEM.getIdentifier())))
                .thenAnswer(invocation -> systemUserSettingsStore.get());
        when(mInterface.putStringForUser(any(ContentResolver.class),
                eq(DISPLAYCOMPAT_SETTINGS_SECURE_KEY), any(String.class),
                eq(CURRENT_USER)))
                .thenAnswer(invocation -> {
                    String value = invocation.getArgument(2);
                    currentUserSettingsStore.set(value);
                    return true;
                });
        when(mInterface.getStringForUser(any(ContentResolver.class),
                eq(DISPLAYCOMPAT_SETTINGS_SECURE_KEY),
                eq(CURRENT_USER)))
                .thenAnswer(invocation -> currentUserSettingsStore.get());


        CarDisplayCompatScaleProvider instance1 = createScaleProvider(config1);
        instance1.setDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY, userScale);
        assertThat(systemUserSettingsStore.get()).contains(String.valueOf(userScale));
        CarDisplayCompatScaleProvider instance2 = createScaleProvider(config2);

        assertThat(instance2.getDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY))
                .isEqualTo(userScale);
    }

    @Test
    public void testOnInterceptActivityLaunch_nullActivityInfo_doesNotAddToMap() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        when(mInfo.getActivityInfo()).thenReturn(null);

        impl.onInterceptActivityLaunch(mInfo);

        assertThat(mPackageToDisplayIdMap.size()).isEqualTo(0);
    }

    @Test
    public void testOnInterceptActivityLaunch_invalidDisplayId_defaultDisplayIdAddedToMap() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        int appUid = 12345;
        ActivityInfo activityInfo = new ActivityInfo();
        activityInfo.applicationInfo = new ApplicationInfo();
        activityInfo.applicationInfo.uid = appUid;
        ActivityOptions activityOptions = ActivityOptions.makeBasic();
        activityOptions.setLaunchDisplayId(INVALID_DISPLAY);
        when(mInfo.getActivityInfo()).thenReturn(activityInfo);
        when(mInfo.getCheckedOptions()).thenReturn(activityOptions);

        impl.onInterceptActivityLaunch(mInfo);

        assertThat(mPackageToDisplayIdMap.get(appUid, /* valueIfKeyNotFound= */ INVALID_DISPLAY))
                .isEqualTo(DEFAULT_DISPLAY);
    }

    @Test
    public void testOnInterceptActivityLaunch_nullCheckedOptions_defaultDisplayIdAddedToMap() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        int appUid = 12345;
        ActivityInfo activityInfo = new ActivityInfo();
        activityInfo.applicationInfo = new ApplicationInfo();
        activityInfo.applicationInfo.uid = appUid;
        when(mInfo.getActivityInfo()).thenReturn(activityInfo);
        when(mInfo.getCheckedOptions()).thenReturn(null);

        impl.onInterceptActivityLaunch(mInfo);

        assertThat(mPackageToDisplayIdMap.get(appUid, /* valueIfKeyNotFound= */ INVALID_DISPLAY))
                .isEqualTo(DEFAULT_DISPLAY);
    }

    @Test
    public void getDensityScaleFactor_returnsSetValue() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        String packageName = "com.test.package";
        float expectedScale = 0.85f;
        mConfig.setScaleFactor(
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, packageName, CURRENT_USER),
                expectedScale);

        float actualScale = impl.getDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY);

        assertThat(actualScale).isEqualTo(expectedScale);
    }

    @Test
    public void getDensityScaleFactor_noConfig_returnsDefaultScale() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        String packageName = "com.test.package.noconfig";

        float actualScale = impl.getDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY);

        assertThat(actualScale).isEqualTo(DEFAULT_SCALE);
    }

    @Test
    public void getDensityScaleFactor_compatModeEnabled_returnsDefaultScale() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        String packageName = "com.test.package";
        mConfig.setScaleFactor(
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, packageName, CURRENT_USER),
                0.85f);
        when(mInterface.getCompatModeScalingFactor(eq(packageName), any(UserHandle.class)))
                .thenReturn(0.9f);

        float actualScale = impl.getDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY);

        assertThat(actualScale).isEqualTo(DEFAULT_SCALE);
    }

    @Test
    public void getDensityScaleFactor_differentUser_returnsDefaultScale() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        String packageName = "com.test.package";
        mConfig.setScaleFactor(
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, packageName, CURRENT_USER),
                0.85f);

        float scaleForAnotherUser = impl.getDensityScaleFactor(packageName, ANOTHER_USER,
                DEFAULT_DISPLAY);

        assertThat(scaleForAnotherUser).isEqualTo(DEFAULT_SCALE);
    }

    @Test
    public void getDensityScaleFactor_differentDisplay_returnsDefaultScale() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        String packageName = "com.test.package";
        int display2 = 2;
        mConfig.setScaleFactor(
                new CarDisplayCompatConfig.Key(DEFAULT_DISPLAY, packageName, CURRENT_USER),
                0.85f);

        float scaleForDisplay2 = impl.getDensityScaleFactor(packageName, CURRENT_USER, display2);

        assertThat(scaleForDisplay2).isEqualTo(DEFAULT_SCALE);
    }

    @Test
    public void setDensityScaleFactor_setsNewValueCorrectly() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        String packageName = "com.test.package";
        float newScale = 0.75f;

        impl.setDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY, newScale);
        float actualScale = impl.getDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY);

        assertThat(actualScale).isEqualTo(newScale);
    }

    @Test
    public void setDensityScaleFactor_updatesExistingValue() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        String packageName = "com.test.package";
        float initialScale = 0.8f;
        float updatedScale = 0.9f;

        impl.setDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY, initialScale);
        impl.setDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY, updatedScale);
        float actualScale = impl.getDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY);

        assertThat(actualScale).isEqualTo(updatedScale);
    }

    @Test
    public void setDensityScaleFactor_valueIsScopedToUser() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        String packageName = "com.test.package";
        float expectedScaleForCurrentUser = 0.85f;
        float expectedScaleForAnotherUser = 0.95f;

        impl.setDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY,
                expectedScaleForCurrentUser);
        impl.setDensityScaleFactor(packageName, ANOTHER_USER, DEFAULT_DISPLAY,
                expectedScaleForAnotherUser);

        float actualScaleForCurrentUser = impl.getDensityScaleFactor(packageName, CURRENT_USER,
                DEFAULT_DISPLAY);
        float actualScaleForAnotherUser = impl.getDensityScaleFactor(packageName, ANOTHER_USER,
                DEFAULT_DISPLAY);

        assertThat(actualScaleForCurrentUser).isEqualTo(expectedScaleForCurrentUser);
        assertThat(actualScaleForAnotherUser).isEqualTo(expectedScaleForAnotherUser);
    }

    @Test
    public void setDensityScaleFactor_valueIsScopedToDisplay() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        String packageName = "com.test.package";
        int display2 = 2;
        float expectedScaleForDefaultDisplay = 0.85f;
        float expectedScaleForDisplay2 = 0.95f;

        impl.setDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY,
                expectedScaleForDefaultDisplay);
        impl.setDensityScaleFactor(packageName, CURRENT_USER, display2, expectedScaleForDisplay2);

        float actualScaleForDefaultDisplay = impl.getDensityScaleFactor(packageName, CURRENT_USER,
                DEFAULT_DISPLAY);
        float actualScaleForDisplay2 = impl.getDensityScaleFactor(packageName, CURRENT_USER,
                display2);

        assertThat(actualScaleForDefaultDisplay).isEqualTo(expectedScaleForDefaultDisplay);
        assertThat(actualScaleForDisplay2).isEqualTo(expectedScaleForDisplay2);
    }

    @Test
    public void setDensityScaleFactor_setNoScale_getReturnsDefaultScale() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        String packageName = "com.test.package";

        impl.setDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY,
                0.85f);
        impl.setDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY, NO_SCALE);
        float actualScale = impl.getDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY);

        assertThat(actualScale).isEqualTo(DEFAULT_SCALE);
    }

    @Test
    public void setDensityScaleFactor_updatesSettingsSecure_whenConfigChanges() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        String packageName = "com.test.package";
        float newScale = 0.75f;

        clearInvocations(mInterface);
        impl.setDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY, newScale);

        verify(mInterface).putStringForUser(eq(mContentResolver),
                eq(DISPLAYCOMPAT_SETTINGS_SECURE_KEY), any(String.class),
                eq(UserHandle.SYSTEM.getIdentifier()));
    }

    @Test
    public void setDensityScaleFactor_forDifferentUser_writesToSystemUser() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        String packageName = "com.test.package";
        float newScale = 0.75f;

        clearInvocations(mInterface);
        impl.setDensityScaleFactor(packageName, ANOTHER_USER, DEFAULT_DISPLAY, newScale);

        verify(mInterface).putStringForUser(eq(mContentResolver),
                eq(DISPLAYCOMPAT_SETTINGS_SECURE_KEY), any(String.class),
                eq(UserHandle.SYSTEM.getIdentifier()));
    }

    @Test
    public void setDensityScaleFactor_doesNotUpdateSettingsSecure_whenConfigIsSame() {
        CarDisplayCompatScaleProvider impl = createScaleProvider();
        String packageName = "com.test.package";
        float scale = 0.75f;

        impl.setDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY, scale);
        clearInvocations(mInterface);
        impl.setDensityScaleFactor(packageName, CURRENT_USER, DEFAULT_DISPLAY, scale);

        verify(mInterface, never()).putStringForUser(any(), any(), any(), anyInt());
    }

    @Test
    public void getCompatScale_returnsCorrectScale_afterUserSwitch() throws NameNotFoundException {
        String pkg1Name = "package1";
        float userScale = 0.5f;
        mApplicationInfo.packageName = pkg1Name;
        ActivityInfo[] activities = new ActivityInfo[1];
        activities[0] = new ActivityInfo();
        mPackageInfo.activities = activities;
        when(mPackageManager.checkSignatures(eq(PLATFORM_PACKAGE_NAME), eq(pkg1Name)))
                .thenReturn(SIGNATURE_NO_MATCH);
        when(mPackageManager.getApplicationInfoAsUser(eq(pkg1Name),
                any(ApplicationInfoFlags.class), any(UserHandle.class)))
                .thenReturn(mApplicationInfo);
        when(mApplicationInfo.isPrivilegedApp()).thenReturn(false);
        when(mInterface.getPackageInfoAsUser(eq(pkg1Name), any(PackageInfoFlags.class),
                any(int.class))).thenReturn(mPackageInfo);
        ArrayList<ApplicationInfo> installedApplications = new ArrayList<>();
        installedApplications.add(mApplicationInfo);
        when(mInterface.getInstalledApplicationsAsUser(any(ApplicationInfoFlags.class), anyInt()))
                .thenReturn(installedApplications);

        CarDisplayCompatScaleProvider impl = createScaleProvider(
                "<config><scale display=\"0\">0.7</scale></config>");
        impl.setDensityScaleFactor(pkg1Name, CURRENT_USER, DEFAULT_DISPLAY, userScale);
        CompatScaleWrapper result = impl.getCompatScaleForUser(pkg1Name, CURRENT_USER);
        assertThat(result).isNotNull();
        assertThat(result.getDensityScaleFactor()).isEqualTo(userScale);

        impl.handleCurrentUserSwitching(UserHandle.of(ANOTHER_USER));
        result = impl.getCompatScaleForUser(pkg1Name, ANOTHER_USER);

        assertThat(result).isNotNull();
        assertThat(result.getDensityScaleFactor()).isEqualTo(0.7f);
    }

    private CarDisplayCompatScaleProvider createScaleProvider() {
        return createScaleProvider("<config></config>");
    }

    private CarDisplayCompatScaleProvider createScaleProvider(String configXml) {
        CarDisplayCompatScaleProvider impl = new CarDisplayCompatScaleProvider(
                mContext, mInterface, mConfig, mPackageToDisplayIdMap) {
            @NonNull
            @Override
            InputStream openReadConfigFile() {
                return new java.io.ByteArrayInputStream(configXml.getBytes());
            }
        };
        impl.init();
        impl.handleCurrentUserSwitching(UserHandle.of(CURRENT_USER));
        return impl;
    }

    private CarDisplayCompatScaleProvider createScaleProvider(CarDisplayCompatConfig config) {
        CarDisplayCompatScaleProvider impl = new CarDisplayCompatScaleProvider(
                mContext, mInterface, config, new SparseIntArray());
        impl.init();
        impl.handleCurrentUserSwitching(UserHandle.of(CURRENT_USER));
        return impl;
    }
}
