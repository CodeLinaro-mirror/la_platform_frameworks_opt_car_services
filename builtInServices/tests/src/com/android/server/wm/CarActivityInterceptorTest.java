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

import static com.android.dx.mockito.inline.extended.ExtendedMockito.mockitoSession;
import static com.google.common.truth.Truth.assertThat;
import static org.junit.Assert.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import android.app.ActivityOptions;
import android.app.role.RoleManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ResolveInfo;
import android.view.Display;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.android.internal.car.CarActivityInterceptor;
import com.android.server.wm.ActivityInterceptorCallback.ActivityInterceptResult;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.MockitoSession;
import org.mockito.quality.Strictness;

import java.util.ArrayList;
import java.util.Arrays;

@RunWith(AndroidJUnit4.class)
public class CarActivityInterceptorTest {
    private static final int DEFAULT_CURRENT_USER_ID = 112;
    private static final int DISPLAY_ID_1 = 0;
    private static final int DISPLAY_ID_2 = 2;
    private CarActivityInterceptor mInterceptor;
    private MockitoSession mMockingSession;
    private WindowContainer.RemoteToken mRootTaskToken1;
    private WindowContainer.RemoteToken mRootTaskToken2;

    @Mock
    private Task mWindowContainer1;
    @Mock
    private Task mWindowContainer2;

    @Mock
    private DisplayContent mDisplayContent1;
    @Mock
    private DisplayContent mDisplayContent2;

    @Mock
    private Display mDisplay1;
    @Mock
    private Display mDisplay2;

    @Mock
    private TaskDisplayArea mTda1;
    @Mock
    private TaskDisplayArea mTda2;
    @Mock
    private ActivityInterceptorCallback mMockInterceptor;
    @Mock
    private CarActivityRoutingHelper mMockRoutingHelper;
    @Mock
    private ActivityInterceptorCallback.ActivityInterceptorInfo mMockInfo;
    @Mock
    private Context mContext;
    @Mock
    private RoleManager mRoleManager;
    @Mock
    private android.content.pm.PackageManager mPackageManager;

    @Before
    public void setUp() {
        mMockingSession = mockitoSession()
                .initMocks(this)
                .strictness(Strictness.LENIENT)
                .startMocking();

        mTda1.mDisplayContent = mDisplayContent1;
        when(mDisplayContent1.getDisplay()).thenReturn(mDisplay1);
        when(mTda1.getDisplayId()).thenReturn(DISPLAY_ID_1);
        when(mDisplay1.getDisplayId()).thenReturn(DISPLAY_ID_1);

        mRootTaskToken1 = new WindowContainer.RemoteToken(mWindowContainer1);
        mWindowContainer1.mRemoteToken = mRootTaskToken1;
        when(mWindowContainer1.getTaskDisplayArea()).thenReturn(mTda1);

        when(mDisplayContent2.getDisplay()).thenReturn(mDisplay2);
        when(mTda2.getDisplayId()).thenReturn(DISPLAY_ID_2);
        when(mDisplay2.getDisplayId()).thenReturn(DISPLAY_ID_2);
        mTda2.mDisplayContent = mDisplayContent2;

        mRootTaskToken2 = new WindowContainer.RemoteToken(mWindowContainer2);
        when(mWindowContainer2.getTaskDisplayArea()).thenReturn(mTda2);
        mWindowContainer2.mRemoteToken = mRootTaskToken2;

        when(mContext.getSystemService(RoleManager.class)).thenReturn(mRoleManager);
        when(mContext.getPackageManager()).thenReturn(mPackageManager);
        when(mRoleManager.getRoleHoldersAsUser(any(), any())).thenReturn(
                new ArrayList<>(Arrays.asList("fakeHome")));
        when(mMockRoutingHelper.canRouteTheActivity(any(), anyInt())).thenReturn(true);
        mInterceptor = new CarActivityInterceptor();
        mInterceptor.init(mMockRoutingHelper);
    }

    @After
    public void tearDown() {
        if (mMockingSession != null) {
            mMockingSession.finishMocking();
        }
    }

    private ActivityInterceptorCallback.ActivityInterceptorInfo createActivityInterceptorInfo(
            String packageName, String activityName, Intent intent, ActivityOptions options,
            int userId) {
        ActivityInfo activityInfo = new ActivityInfo();
        activityInfo.packageName = packageName;
        activityInfo.name = activityName;
        ActivityInterceptorCallback.ActivityInterceptorInfo.Builder builder =
                new ActivityInterceptorCallback.ActivityInterceptorInfo.Builder(
                        /* callingUId= */ 0, /* callingPid= */ 0, /* realCallingUid= */ 0,
                        /* realCallingPid= */ 0, /* userId= */ userId, intent,
                        new ResolveInfo(), activityInfo);
        builder.setCheckedOptions(options);
        return builder.build();
    }

    private ActivityInterceptorCallback.ActivityInterceptorInfo
            createActivityInterceptorInfoWithCustomIntent(
            String packageName, String activityName, Intent intent) {
        return createActivityInterceptorInfo(packageName, activityName, intent,
                ActivityOptions.makeBasic(), DEFAULT_CURRENT_USER_ID);
    }

    @Test
    public void interceptActivityLaunch_nullIntent_returnsNull() {
        ActivityInterceptorCallback.ActivityInterceptorInfo info =
                createActivityInterceptorInfoWithCustomIntent("com.example.app3",
                        "com.example.app3.MainActivity", /* intent= */ null);

        ActivityInterceptResult result =
                mInterceptor.onInterceptActivityLaunch(info);

        assertThat(result).isNull();
    }

    @Test
    public void registerInterceptor_works() {
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.setComponent(
                ComponentName.unflattenFromString("testPackage" + "/" + "testActivity"));
        when(mMockInfo.getIntent()).thenReturn(intent);
        when(mMockInfo.getCallingPackage()).thenReturn("testPackage");
        mInterceptor.registerInterceptor(0, mMockInterceptor);
        mInterceptor.onInterceptActivityLaunch(mMockInfo);
        verify(mMockInterceptor, times(1)).onInterceptActivityLaunch(any());
    }

    @Test
    public void unregisterInterceptor_works() {
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.setComponent(
                ComponentName.unflattenFromString("testPackage" + "/" + "testActivity"));
        when(mMockInfo.getIntent()).thenReturn(intent);
        when(mMockInfo.getCallingPackage()).thenReturn("testPackage");
        mInterceptor.registerInterceptor(0, mMockInterceptor);
        mInterceptor.onInterceptActivityLaunch(mMockInfo);

        mInterceptor.unregisterInterceptor(0);
        mInterceptor.onInterceptActivityLaunch(mMockInfo);
        verify(mMockInterceptor, times(1)).onInterceptActivityLaunch(any());
    }

    @Test
    public void registerInterceptor_respectsOrder() {
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.setComponent(
                ComponentName.unflattenFromString("testPackage" + "/" + "testActivity"));
        when(mMockInfo.getIntent()).thenReturn(intent);
        when(mMockInfo.getCallingPackage()).thenReturn("testPackage");
        ActivityInterceptorCallback interceptor1 = mock(ActivityInterceptorCallback.class);
        ActivityInterceptorCallback interceptor2 = mock(ActivityInterceptorCallback.class);

        mInterceptor.registerInterceptor(0, interceptor1);
        mInterceptor.registerInterceptor(1, interceptor2);
        mInterceptor.onInterceptActivityLaunch(mMockInfo);

        InOrder inOrder = inOrder(interceptor1, interceptor2);
        inOrder.verify(interceptor1).onInterceptActivityLaunch(any());
        inOrder.verify(interceptor2).onInterceptActivityLaunch(any());
    }

    @Test
    public void registerInterceptor_existingIndex_throwsException() throws Exception {
        mInterceptor.registerInterceptor(0, mMockInterceptor);
        var thrown =
                assertThrows(IllegalArgumentException.class,
                        () -> mInterceptor.registerInterceptor(0, mMockInterceptor));
        assertThat(thrown).hasMessageThat()
                .contains("Another interceptor is registered at index: 0");
    }

    @Test
    public void unregisterInterceptor_throwsException() {
        var thrown =
                assertThrows(IllegalArgumentException.class,
                        () -> mInterceptor.unregisterInterceptor(0));
        assertThat(thrown).hasMessageThat()
                .contains("No interceptor is registered at index: 0");
    }
}
