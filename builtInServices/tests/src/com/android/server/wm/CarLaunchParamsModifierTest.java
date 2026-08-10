/*
 * Copyright (C) 2019 The Android Open Source Project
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

import static android.app.WindowConfiguration.WINDOWING_MODE_FULLSCREEN;
import static android.app.WindowConfiguration.WINDOWING_MODE_UNDEFINED;
import static android.view.Display.DEFAULT_DISPLAY;
import static android.view.Display.FLAG_PRIVATE;
import static android.view.Display.FLAG_TRUSTED;
import static android.view.Display.INVALID_DISPLAY;

import static androidx.test.platform.app.InstrumentationRegistry.getInstrumentation;

import static com.android.dx.mockito.inline.extended.ExtendedMockito.doReturn;
import static com.android.dx.mockito.inline.extended.ExtendedMockito.mockitoSession;
import static com.android.dx.mockito.inline.extended.ExtendedMockito.spyOn;
import static com.android.dx.mockito.inline.extended.ExtendedMockito.when;
import static com.android.server.wm.LaunchParamsController.LaunchParamsModifier.PHASE_BOUNDS;
import static com.android.server.wm.LaunchParamsController.LaunchParamsModifier.PHASE_DISPLAY;

import static com.google.common.truth.Truth.assertThat;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.testng.Assert.assertThrows;

import android.annotation.UserIdInt;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.ActivityTaskManager;
import android.app.role.RoleManager;
import android.car.app.CarActivityManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.hardware.display.DisplayManager;
import android.os.IBinder;
import android.os.ServiceSpecificException;
import android.os.UserHandle;
import android.platform.test.annotations.DisableFlags;
import android.platform.test.annotations.EnableFlags;
import android.platform.test.flag.junit.SetFlagsRule;
import android.view.Display;
import android.view.SurfaceControl;
import android.window.DisplayAreaOrganizer;

import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.android.internal.policy.AttributeCache;
import com.android.server.LocalServices;
import com.android.server.display.color.ColorDisplayService;
import com.android.server.input.InputManagerService;
import com.android.server.pm.UserManagerInternal;
import com.android.server.policy.WindowManagerPolicy;
import com.android.window.flags.Flags;

import org.junit.After;
import org.junit.Before;
import org.junit.Ignore;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.mockito.Mock;
import org.mockito.MockitoSession;
import org.mockito.quality.Strictness;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

/**
 * Tests for {@link CarLaunchParamsModifier}
 * Build/Install/Run:
 *  atest FrameworkOptCarServicesUpdatableTest:CarLaunchParamsModifierTest
 */
@RunWith(AndroidJUnit4.class)
public class CarLaunchParamsModifierTest {
    private static final String NAMESPACE_KEY = "android.car.systemui.caractivityinterceptor";
    private static final String LAUNCH_CONTAINER_FOR_REDIRECTED_LAUNCH =
            NAMESPACE_KEY + ".launch_container_for_redirected_launch";
    private static final String LAUNCH_REDIRECT_ON_CONTAINER =
            NAMESPACE_KEY + ".launch_redirect_on_container";
    @Rule
    public final SetFlagsRule mSetFlagsRule = new SetFlagsRule();

    // TODO(b/262267582): Use these constants directly in the tests and remove the corresponding
    // mock variables.
    private static final int PASSENGER_DISPLAY_ID_10 = 10;
    private static final int PASSENGER_DISPLAY_ID_11 = 11;
    private static final int RANDOM_DISPLAY_ID_99 = 99;
    private static final int VIRTUAL_DISPLAY_ID_2 = 2;
    private static final int OVERLAY_DISPLAY_ID_3 = 3;
    private static final int FEATURE_MAP_ID = 1111;

    private static final int TEST_USER_ID = 10001;
    private static final int TEST_USER_ID_2 = 10002;

    private MockitoSession mMockingSession;

    private CarLaunchParamsModifier mModifier;

    private Context mContext;
    private WindowManagerService mWindowManagerService;
    private final WindowManagerGlobalLock mWindowManagerGlobalLock = new WindowManagerGlobalLock();

    @Mock
    private DisplayManager mDisplayManager;
    @Mock
    private ActivityTaskManagerService mActivityTaskManagerService;
    @Mock
    private ActivityTaskSupervisor mActivityTaskSupervisor;
    @Mock
    private RecentTasks mRecentTasks;
    @Mock
    private ColorDisplayService.ColorDisplayServiceInternal mColorDisplayServiceInternal;
    @Mock
    private RootWindowContainer mRootWindowContainer;
    @Mock
    private LaunchParamsController mLaunchParamsController;
    @Mock
    private PackageConfigPersister mPackageConfigPersister;
    @Mock
    private InputManagerService mInputManagerService;
    @Mock
    private UserManagerInternal mUserManagerInternal;
    @Mock
    private AppCompatConfiguration mAppCompatConfiguration;

    @Mock
    private Display mDisplay0ForDriver;
    private TaskDisplayArea mDisplayArea0ForDriver;
    @Mock
    private Display mDisplay1Private;
    private TaskDisplayArea mDisplayArea1Private;
    @Mock
    private Display mDisplay10ForPassenger;
    private TaskDisplayArea mDisplayArea10ForPassenger;
    @Mock
    private Display mDisplay11ForPassenger;
    private TaskDisplayArea mDisplayArea11ForPassenger;
    @Mock
    private Display mDisplay2Virtual;
    private TaskDisplayArea mDisplayArea2Virtual;
    @Mock
    private Display mDisplay3Overlay;
    private TaskDisplayArea mDisplayArea3Overlay;
    @Mock
    private Display mDisplay99Random;
    @Mock
    private CarDisplayCompatScaleProvider mMockCarDisplayCompatScaleProvider;
    private TaskDisplayArea mDisplayArea99Random;

    private TaskDisplayArea mMapTaskDisplayArea;

    // All mocks from here before CarLaunchParamsModifier are arguments for
    // LaunchParamsModifier.onCalculate() call.
    @Mock
    private Task mTask;
    @Mock
    private ActivityInfo.WindowLayout mWindowLayout;
    private ActivityRecord mActivityRecordActivity;
    @Mock
    private ActivityRecord mActivityRecordSource;
    @Mock
    private ActivityOptions mActivityOptions;
    @Mock
    private LaunchParamsController.LaunchParams mCurrentParams;
    @Mock
    private LaunchParamsController.LaunchParams mOutParams;
    @Mock
    private Task mSourceTask;
    @Mock
    private Task mSourceRootTask;

    private WindowContainer.RemoteToken mSourceRootTaskToken;
    private Task mMockTask;
    private CarServiceHelperTaskStackRepository mTaskStackRepository;
    private RoleManager mRoleManager;

    private TaskDisplayArea mockDisplay(Display display, int displayId, int flags, int type) {
        when(mDisplayManager.getDisplay(displayId)).thenReturn(display);
        when(display.getDisplayId()).thenReturn(displayId);
        when(display.getFlags()).thenReturn(flags);
        when(display.getType()).thenReturn(type);

        // Return the same id as the display for simplicity
        DisplayContent dc = mock(DisplayContent.class);
        TaskDisplayArea defaultTaskDisplayArea = new TaskDisplayArea(mWindowManagerService,
                "defaultTDA#" + displayId, DisplayAreaOrganizer.FEATURE_DEFAULT_TASK_CONTAINER,
                false /* createdByOrganizer */, true /* canHostHomeTask */);
        defaultTaskDisplayArea.mDisplayContent = dc;
        when(mRootWindowContainer.getDisplayContent(displayId)).thenReturn(dc);
        when(mRootWindowContainer.getDisplayContentOrCreate(displayId)).thenReturn(dc);
        when(dc.getDisplay()).thenReturn(display);
        when(dc.getDisplayId()).thenReturn(displayId);
        when(dc.getDefaultTaskDisplayArea()).thenReturn(defaultTaskDisplayArea);
        when(dc.isTrusted()).thenReturn((flags & FLAG_TRUSTED) == FLAG_TRUSTED);
        return defaultTaskDisplayArea;
    }

    @Before
    public void setUp() {
        mMockingSession = mockitoSession()
                .initMocks(this)
                .mockStatic(ActivityTaskManager.class)
                .mockStatic(Task.class)
                .strictness(Strictness.LENIENT)
                .startMocking();

        mContext = getInstrumentation().getTargetContext();
        spyOn(mContext);
        doReturn(mDisplayManager).when(mContext).getSystemService(eq(DisplayManager.class));

        doReturn(mActivityTaskManagerService).when(() -> ActivityTaskManager.getService());
        when(mActivityTaskManagerService.getUserManagerInternal()).thenReturn(mUserManagerInternal);
        mActivityTaskManagerService.mTaskSupervisor = mActivityTaskSupervisor;
        when(mActivityTaskSupervisor.getLaunchParamsController()).thenReturn(
                mLaunchParamsController);
        mActivityTaskManagerService.mSupportsMultiDisplay = true;
        mActivityTaskManagerService.mRootWindowContainer = mRootWindowContainer;
        mActivityTaskManagerService.mPackageConfigPersister = mPackageConfigPersister;
        mActivityTaskManagerService.mWindowOrganizerController =
                new WindowOrganizerController(mActivityTaskManagerService);
        mActivityTaskManagerService.mContext = mContext;
        when(mActivityTaskManagerService.getTransitionController()).thenCallRealMethod();
        when(mActivityTaskManagerService.getRecentTasks()).thenReturn(mRecentTasks);
        when(mActivityTaskManagerService.getGlobalLock()).thenReturn(mWindowManagerGlobalLock);
        when(mActivityTaskManagerService.getUiContext()).thenReturn(mContext);

        LocalServices.removeServiceForTest(UserManagerInternal.class);
        LocalServices.addService(UserManagerInternal.class, mUserManagerInternal);
        when(mUserManagerInternal.getUserAssignedToDisplay(anyInt()))
                .thenReturn(UserHandle.USER_NULL);
        when(mUserManagerInternal.getUserAssignedToDisplay(eq(Display.DEFAULT_DISPLAY)))
                .thenReturn(0);
        when(mUserManagerInternal.getMainDisplayAssignedToUser(anyInt()))
                .thenReturn(INVALID_DISPLAY);

        WindowManagerServiceTestSupport.tearDownService();
        mWindowManagerService = WindowManagerServiceTestSupport.setUpService(mContext,
                mInputManagerService, mock(WindowManagerPolicy.class),
                mActivityTaskManagerService, mock(DisplayWindowSettingsProvider.class),
                new SurfaceControl.Transaction(), new SurfaceControl.Builder(),
                mAppCompatConfiguration);
        // WindowManagerService constructor would new RootWindowContainer, RootWindowContainer
        // constructor would update the mRootWindowContainer field in ActivityTaskSupervisor
        // to point to itself. Therefore, we need to replace it here to use the mock for testing.
        mActivityTaskSupervisor.mRootWindowContainer = mRootWindowContainer;

        mActivityTaskManagerService.mWindowManager = mWindowManagerService;
        mRootWindowContainer.mWindowManager = mWindowManagerService;

        AttributeCache.init(getInstrumentation().getTargetContext());
        LocalServices.addService(ColorDisplayService.ColorDisplayServiceInternal.class,
                mColorDisplayServiceInternal);
        when(mActivityOptions.getLaunchDisplayId()).thenReturn(INVALID_DISPLAY);
        mDisplayArea0ForDriver = mockDisplay(mDisplay0ForDriver, DEFAULT_DISPLAY,
                FLAG_TRUSTED, /* type= */ 0);
        DisplayContent defaultDC = mRootWindowContainer.getDisplayContentOrCreate(DEFAULT_DISPLAY);
        mMapTaskDisplayArea = new TaskDisplayArea(mWindowManagerService, "MapTDA", FEATURE_MAP_ID,
                false /* createdByOrganizer */, true /* canHostHomeTask */);
        mMapTaskDisplayArea.mDisplayContent = defaultDC;
        doAnswer((invocation) -> {
            Function<TaskDisplayArea, TaskDisplayArea> callback = invocation.getArgument(0);
            return callback.apply(mMapTaskDisplayArea);
        }).when(defaultDC).getItemFromTaskDisplayAreas(any());
        when(mActivityRecordSource.getDisplayContent()).thenReturn(defaultDC);
        mActivityRecordSource.mDisplayContent = defaultDC;

        mDisplayArea10ForPassenger = mockDisplay(mDisplay10ForPassenger, PASSENGER_DISPLAY_ID_10,
                FLAG_TRUSTED, /* type= */ 0);
        mDisplayArea11ForPassenger = mockDisplay(mDisplay11ForPassenger, PASSENGER_DISPLAY_ID_11,
                FLAG_TRUSTED, /* type= */ 0);
        mDisplayArea1Private = mockDisplay(mDisplay1Private, 1,
                FLAG_TRUSTED | FLAG_PRIVATE, /* type= */ 0);
        mDisplayArea2Virtual = mockDisplay(mDisplay2Virtual, VIRTUAL_DISPLAY_ID_2,
                FLAG_PRIVATE, /* type= */ 0);
        mDisplayArea3Overlay = mockDisplay(mDisplay3Overlay, OVERLAY_DISPLAY_ID_3,
                FLAG_TRUSTED, /* type= */ Display.TYPE_OVERLAY);
        mDisplayArea99Random = mockDisplay(mDisplay99Random, RANDOM_DISPLAY_ID_99,
                FLAG_TRUSTED, /* type= */ 0);

        Display[] displays = new Display[]{mDisplay0ForDriver, mDisplay1Private,
                mDisplay10ForPassenger, mDisplay11ForPassenger, mDisplay2Virtual,
                mDisplay3Overlay, mDisplay99Random};
        when(mDisplayManager.getDisplays()).thenReturn(displays);

        mRoleManager = mock(RoleManager.class);
        when(mContext.getSystemService(RoleManager.class)).thenReturn(mRoleManager);
        when(mRoleManager.getRoleHoldersAsUser(eq(RoleManager.ROLE_HOME), any(UserHandle.class)))
                .thenReturn(List.of("fakeHome"));

        mModifier = new CarLaunchParamsModifier(mContext);
        mTaskStackRepository = new CarServiceHelperTaskStackRepository();

        mModifier.setDependencies(mMockCarDisplayCompatScaleProvider, mTaskStackRepository);
        mModifier.init();

        when(mActivityRecordSource.getTask()).thenReturn(mSourceTask);
        when(mSourceTask.getRootTask()).thenReturn(mSourceRootTask);

        mSourceRootTaskToken = new WindowContainer.RemoteToken(mSourceRootTask);
        mSourceRootTask.mRemoteToken = mSourceRootTaskToken;



        mMockTask = mock(Task.class);

        when(mMockTask.getUserId()).thenAnswer(inv -> {
            if (mTask != null) {
                return mTask.mUserId;
            }
            return UserHandle.USER_SYSTEM;
        });
        when(mMockTask.getRootTask()).thenReturn(mMockTask);
        when(mMockTask.getTask()).thenReturn(mSourceRootTask);
        mMockTask.mRemoteToken = mSourceRootTaskToken;

        TaskDisplayArea mockTDAWrapper = mock(TaskDisplayArea.class);
        when(mMockTask.getTaskDisplayArea()).thenReturn(mockTDAWrapper);
        TaskDisplayArea mockTDA = mock(TaskDisplayArea.class);
        when(mockTDAWrapper.getTaskDisplayArea()).thenReturn(mockTDA);
        when(mockTDA.getDisplayId()).thenReturn(DEFAULT_DISPLAY);

        mockTask(mSourceRootTaskToken, DEFAULT_DISPLAY, UserHandle.USER_SYSTEM);
    }

    @After
    public void tearDown() {
        LocalServices.removeServiceForTest(ColorDisplayService.ColorDisplayServiceInternal.class);
        WindowManagerServiceTestSupport.tearDownService();
        // If the exception is thrown during the MockingSession setUp, mMockingSession can be null.
        if (mMockingSession != null) {
            mMockingSession.finishMocking();
        }
    }

    private Task mockTask(IBinder token, int displayId, int userId) {
        Task mockTask = mock(Task.class);
        TaskDisplayArea mockTdaWrapper = mock(TaskDisplayArea.class);

        Display mockDisplay;
        if (displayId == DEFAULT_DISPLAY) {
            mockDisplay = mDisplay0ForDriver;
        } else if (displayId == PASSENGER_DISPLAY_ID_10) {
            mockDisplay = mDisplay10ForPassenger;
        } else {
            mockDisplay = mock(Display.class);
            when(mockDisplay.getDisplayId()).thenReturn(displayId);
        }

        mockTask.mRemoteToken = (WindowContainer.RemoteToken) token;
        when(mockTask.getTaskDisplayArea()).thenReturn(mockTdaWrapper);

        when(mUserManagerInternal.getUserAssignedToDisplay(displayId)).thenReturn(userId);

        return mockTask;
    }

    private void assertDisplayIsAllowed(@UserIdInt int userId, Display display) {
        mTask.mUserId = userId;
        final int displayId = display.getDisplayId();
        if (Flags.alignDisplayAreaResolution()) {
            when(mActivityOptions.getLaunchDisplayId()).thenReturn(displayId);
        } else {
            mCurrentParams.mPreferredTaskDisplayArea = mRootWindowContainer
                    .getDisplayContentOrCreate(displayId).getDefaultTaskDisplayArea();
        }
        assertThat(mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null , PHASE_DISPLAY,
                mCurrentParams, mOutParams))
                .isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_SKIP);
    }

    private void assertDisplayIsReassigned(@UserIdInt int userId, Display displayRequested,
            Display displayAssigned) {
        assertThat(displayRequested.getDisplayId()).isNotEqualTo(displayAssigned.getDisplayId());
        mTask.mUserId = userId;
        when(mMockTask.getUserId()).thenReturn(userId);
        final int requestedDisplayId = displayRequested.getDisplayId();
        final TaskDisplayArea requestedTaskDisplayArea = mRootWindowContainer
                .getDisplayContentOrCreate(requestedDisplayId).getDefaultTaskDisplayArea();
        final int assignedDisplayId = displayAssigned.getDisplayId();
        final TaskDisplayArea assignedTaskDisplayArea = mRootWindowContainer
                .getDisplayContentOrCreate(assignedDisplayId).getDefaultTaskDisplayArea();
        if (Flags.alignDisplayAreaResolution()) {
            when(mActivityOptions.getLaunchDisplayId()).thenReturn(requestedDisplayId);
        } else {
            mCurrentParams.mPreferredTaskDisplayArea = requestedTaskDisplayArea;
        }
        assertThat(mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null, PHASE_DISPLAY,
                mCurrentParams, mOutParams))
                .isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_DONE);
        assertThat(mOutParams.mPreferredTaskDisplayArea).isEqualTo(assignedTaskDisplayArea);
    }

    private void assertDisplayIsAssigned(
            @UserIdInt int userId, TaskDisplayArea expectedDisplayArea) {
        if (mTask != null) {
            mTask.mUserId = userId;
            when(mMockTask.getUserId()).thenReturn(userId);
        }
        mCurrentParams.mPreferredTaskDisplayArea = null;
        assertThat(mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null, PHASE_DISPLAY,
                mCurrentParams, mOutParams))
                .isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_DONE);
        assertThat(mOutParams.mPreferredTaskDisplayArea).isEqualTo(expectedDisplayArea);
    }

    private void assertNoDisplayIsAssigned(@UserIdInt int userId) {
        mTask.mUserId = userId;
        mCurrentParams.mPreferredTaskDisplayArea = null;
        assertThat(mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null, PHASE_DISPLAY,
                mCurrentParams, mOutParams))
                .isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_SKIP);
        assertThat(mOutParams.mPreferredTaskDisplayArea).isNull();
    }

    private ActivityRecord buildActivityRecord(String packageName, String className,
            Intent intent) {
        ActivityInfo info = new ActivityInfo();
        info.packageName = packageName;
        info.name = className;
        info.applicationInfo = new ApplicationInfo();
        info.applicationInfo.packageName = packageName;
        if (intent == null) {
            intent = new Intent();
            intent.setClassName(packageName, className);
        }

        ActivityRecord record = new ActivityRecord.Builder(mActivityTaskManagerService)
                .setIntent(intent)
                .setActivityInfo(info)
                .setConfiguration(new Configuration())
                .build();
        record.mDisplayContent = mRootWindowContainer.getDisplayContentOrCreate(DEFAULT_DISPLAY);
        return record;
    }

    private ActivityRecord buildActivityRecord(String packageName, String className) {
        return buildActivityRecord(packageName, className, null);
    }

    private ActivityRecord buildActivityRecord(ComponentName componentName) {
        return buildActivityRecord(componentName.getPackageName(), componentName.getClassName());
    }

    private ActivityRecord buildActivityRecord(ComponentName componentName, Intent intent) {
        return buildActivityRecord(componentName.getPackageName(), componentName.getClassName(),
                intent);
    }

    @Test
    @SuppressWarnings("DirectInvocationOnMock")
    public void testPassengerChange_requiresDisplayCompat_needsSafeRegionBoundsTrue() {
        mModifier.setPassengerDisplays(new int[]{mDisplay10ForPassenger.getDisplayId(),
                mDisplay11ForPassenger.getDisplayId()});

        int passengerUserId1 = 100;
        mModifier.setDisplayAllowListForUser(passengerUserId1,
                new int[]{mDisplay11ForPassenger.getDisplayId()});

        int passengerUserId2 = 101;
        mModifier.setDisplayAllowListForUser(passengerUserId2,
                new int[]{mDisplay11ForPassenger.getDisplayId()});

        Intent intent = getDisplayCompatRequiredActivity();
        mActivityRecordActivity = buildActivityRecord(intent.getComponent(), intent);

        // 11 not allowed, so reassigned to the 1st passenger display. This will return RESULT_DONE
        assertDisplayIsReassigned(passengerUserId1, mDisplay11ForPassenger, mDisplay10ForPassenger);

        mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null, PHASE_BOUNDS,
                mCurrentParams, mOutParams);
        // Since activity is display compat, mNeedsSafeRegionBounds should be true
        assertThat(mOutParams.mNeedsSafeRegionBounds).isTrue();
    }

    @Test
    public void testActivityRequiresDisplayCompat_needsSafeRegionBoundsTrue() {
        Intent intent = getDisplayCompatRequiredActivity();
        mActivityRecordActivity = buildActivityRecord(intent.getComponent(), intent);

        assertThat(mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null, PHASE_BOUNDS,
                mCurrentParams, mOutParams))
                .isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_CONTINUE);
        assertThat(mOutParams.mNeedsSafeRegionBounds).isTrue();
    }

    /**
     * Returns an {@link Intent} associated with an {@link android.app.Activity} that needs to run
     * in display compat mode.
     */
    private Intent getDisplayCompatRequiredActivity() {
        ComponentName displayCompatActivity =
                ComponentName.unflattenFromString("com.test/.DisplayCompatRequiredActivity");
        Intent intent = new Intent(Intent.ACTION_MAIN);
        intent.setComponent(displayCompatActivity);
        when(mMockCarDisplayCompatScaleProvider
                .requiresDisplayCompat(eq(displayCompatActivity.getPackageName()), any(int.class)))
                .thenReturn(true);
        return intent;
    }

    @Test
    public void testNoPolicySet() {
        final int randomUserId = 1000;
        // policy not set set, so do not apply any enforcement.
        assertDisplayIsAllowed(randomUserId, mDisplay0ForDriver);
        assertDisplayIsAllowed(randomUserId, mDisplay10ForPassenger);

        assertDisplayIsAllowed(UserHandle.USER_SYSTEM, mDisplay0ForDriver);
        assertDisplayIsAllowed(UserHandle.USER_SYSTEM, mDisplay10ForPassenger);

        assertDisplayIsAllowed(ActivityManager.getCurrentUser(), mDisplay0ForDriver);
        assertDisplayIsAllowed(ActivityManager.getCurrentUser(), mDisplay10ForPassenger);
    }

    private void assertAllDisplaysAllowedForUser(int userId) {
        assertDisplayIsAllowed(userId, mDisplay0ForDriver);
        assertDisplayIsAllowed(userId, mDisplay10ForPassenger);
        assertDisplayIsAllowed(userId, mDisplay11ForPassenger);
    }

    @Test
    public void testAllowAllForDriverDuringBoot() {
        mModifier.setPassengerDisplays(new int[]{mDisplay10ForPassenger.getDisplayId(),
                mDisplay10ForPassenger.getDisplayId()});

        // USER_SYSTEM should be allowed always
        assertAllDisplaysAllowedForUser(UserHandle.USER_SYSTEM);
    }

    @Ignore("b/429003504") // TODO(b/429003504): update the test
    @Test
    public void testAllowAllForDriverAfterUserSwitching() {
        mModifier.setPassengerDisplays(new int[]{mDisplay10ForPassenger.getDisplayId(),
                mDisplay10ForPassenger.getDisplayId()});

        final int driver1 = 10;
        mModifier.handleCurrentUserSwitching(driver1);
        assertAllDisplaysAllowedForUser(driver1);
        assertAllDisplaysAllowedForUser(UserHandle.USER_SYSTEM);

        final int driver2 = 10;
        mModifier.handleCurrentUserSwitching(driver2);
        assertAllDisplaysAllowedForUser(driver2);
        assertAllDisplaysAllowedForUser(UserHandle.USER_SYSTEM);
    }

    @Test
    public void testPassengerAllowed() {
        mModifier.setPassengerDisplays(new int[]{mDisplay10ForPassenger.getDisplayId(),
                mDisplay11ForPassenger.getDisplayId()});

        final int passengerUserId = 100;
        mModifier.setDisplayAllowListForUser(passengerUserId,
                new int[]{mDisplay10ForPassenger.getDisplayId()});

        assertDisplayIsAllowed(passengerUserId, mDisplay10ForPassenger);
    }

    @Test
    public void testPassengerChange() {
        mModifier.setPassengerDisplays(new int[]{mDisplay10ForPassenger.getDisplayId(),
                mDisplay11ForPassenger.getDisplayId()});

        int passengerUserId1 = 100;
        mModifier.setDisplayAllowListForUser(passengerUserId1,
                new int[]{mDisplay11ForPassenger.getDisplayId()});

        assertDisplayIsAllowed(passengerUserId1, mDisplay11ForPassenger);

        int passengerUserId2 = 101;
        mModifier.setDisplayAllowListForUser(passengerUserId2,
                new int[]{mDisplay11ForPassenger.getDisplayId()});

        assertDisplayIsAllowed(passengerUserId2, mDisplay11ForPassenger);
        // 11 not allowed, so reassigned to the 1st passenger display
        assertDisplayIsReassigned(passengerUserId1, mDisplay11ForPassenger, mDisplay10ForPassenger);
    }

    @Test
    public void testPassengerNotAllowed() {
        mModifier.setPassengerDisplays(new int[]{mDisplay10ForPassenger.getDisplayId(),
                mDisplay11ForPassenger.getDisplayId()});

        final int passengerUserId = 100;
        mModifier.setDisplayAllowListForUser(
                passengerUserId, new int[]{mDisplay10ForPassenger.getDisplayId()});

        assertDisplayIsReassigned(passengerUserId, mDisplay0ForDriver, mDisplay10ForPassenger);
        assertDisplayIsReassigned(passengerUserId, mDisplay11ForPassenger, mDisplay10ForPassenger);
    }

    @Test
    public void testPassengerNotAllowedAfterUserSwitch() {
        mModifier.setPassengerDisplays(new int[]{mDisplay10ForPassenger.getDisplayId(),
                mDisplay11ForPassenger.getDisplayId()});

        int passengerUserId = 100;
        mModifier.setDisplayAllowListForUser(
                passengerUserId, new int[]{mDisplay11ForPassenger.getDisplayId()});
        assertDisplayIsAllowed(passengerUserId, mDisplay11ForPassenger);

        mModifier.handleCurrentUserSwitching(2);

        assertDisplayIsReassigned(passengerUserId, mDisplay0ForDriver, mDisplay10ForPassenger);
        assertDisplayIsReassigned(passengerUserId, mDisplay11ForPassenger, mDisplay10ForPassenger);
    }

    @Test
    public void testPassengerNotAllowedAfterAssigningCurrentUser() {
        mModifier.setPassengerDisplays(new int[]{mDisplay10ForPassenger.getDisplayId(),
                mDisplay11ForPassenger.getDisplayId()});

        int passengerUserId = 100;
        mModifier.setDisplayAllowListForUser(
                passengerUserId, new int[]{mDisplay11ForPassenger.getDisplayId()});
        assertDisplayIsAllowed(passengerUserId, mDisplay11ForPassenger);

        mModifier.setDisplayAllowListForUser(
                UserHandle.USER_SYSTEM, new int[]{mDisplay11ForPassenger.getDisplayId()});

        assertDisplayIsReassigned(passengerUserId, mDisplay0ForDriver, mDisplay10ForPassenger);
        assertDisplayIsReassigned(passengerUserId, mDisplay11ForPassenger, mDisplay10ForPassenger);
    }

    @Test
    public void testPassengerDisplayRemoved() {
        mModifier.setPassengerDisplays(new int[]{mDisplay10ForPassenger.getDisplayId(),
                mDisplay11ForPassenger.getDisplayId()});

        final int passengerUserId = 100;
        when(mUserManagerInternal.getUserAssignedToDisplay(DEFAULT_DISPLAY))
                .thenReturn(passengerUserId);
        mModifier.setDisplayAllowListForUser(passengerUserId,
                new int[]{mDisplay10ForPassenger.getDisplayId(),
                        mDisplay11ForPassenger.getDisplayId()});

        assertDisplayIsAllowed(passengerUserId, mDisplay10ForPassenger);
        assertDisplayIsAllowed(passengerUserId, mDisplay11ForPassenger);

        mModifier.mDisplayListener.onDisplayRemoved(mDisplay11ForPassenger.getDisplayId());

        assertDisplayIsAllowed(passengerUserId, mDisplay10ForPassenger);
        assertDisplayIsReassigned(passengerUserId, mDisplay11ForPassenger, mDisplay10ForPassenger);
    }

    @Test
    public void testPassengerDisplayRemovedFromSetPassengerDisplays() {
        mModifier.setPassengerDisplays(new int[]{mDisplay10ForPassenger.getDisplayId(),
                mDisplay11ForPassenger.getDisplayId()});

        final int passengerUserId = 100;
        mModifier.setDisplayAllowListForUser(passengerUserId,
                new int[]{mDisplay10ForPassenger.getDisplayId(),
                        mDisplay11ForPassenger.getDisplayId()});

        assertDisplayIsAllowed(passengerUserId, mDisplay10ForPassenger);
        assertDisplayIsAllowed(passengerUserId, mDisplay11ForPassenger);

        mModifier.setPassengerDisplays(new int[]{mDisplay10ForPassenger.getDisplayId()});

        assertDisplayIsAllowed(passengerUserId, mDisplay10ForPassenger);
        assertDisplayIsReassigned(passengerUserId, mDisplay11ForPassenger, mDisplay10ForPassenger);
    }

    @Test
    public void testIgnorePrivateDisplay() {
        mModifier.setPassengerDisplays(new int[]{mDisplay10ForPassenger.getDisplayId(),
                mDisplay11ForPassenger.getDisplayId()});

        final int passengerUserId = 100;
        mModifier.setDisplayAllowListForUser(passengerUserId,
                new int[]{mDisplay10ForPassenger.getDisplayId(),
                        mDisplay10ForPassenger.getDisplayId()});

        assertDisplayIsAllowed(passengerUserId, mDisplay1Private);
    }

    @Test
    @Ignore("b/429003504") // TODO(b/429003504): update the test
    public void testDriverPassengerSwap() {
        mModifier.setPassengerDisplays(new int[]{mDisplay10ForPassenger.getDisplayId(),
                mDisplay11ForPassenger.getDisplayId()});

        final int wasDriver = 10;
        final int wasPassenger = 11;
        mModifier.handleCurrentUserSwitching(wasDriver);
        mModifier.setDisplayAllowListForUser(wasPassenger,
                new int[]{mDisplay10ForPassenger.getDisplayId(),
                        mDisplay11ForPassenger.getDisplayId()});

        assertDisplayIsAllowed(wasDriver, mDisplay0ForDriver);
        assertDisplayIsAllowed(wasDriver, mDisplay10ForPassenger);
        assertDisplayIsAllowed(wasDriver, mDisplay11ForPassenger);
        assertDisplayIsReassigned(wasPassenger, mDisplay0ForDriver, mDisplay10ForPassenger);
        assertDisplayIsAllowed(wasPassenger, mDisplay10ForPassenger);
        assertDisplayIsAllowed(wasPassenger, mDisplay11ForPassenger);

        final int driver = wasPassenger;
        final int passenger = wasDriver;
        mModifier.handleCurrentUserSwitching(driver);
        mModifier.setDisplayAllowListForUser(passenger,
                new int[]{mDisplay10ForPassenger.getDisplayId(),
                        mDisplay11ForPassenger.getDisplayId()});

        assertDisplayIsAllowed(driver, mDisplay0ForDriver);
        assertDisplayIsAllowed(driver, mDisplay10ForPassenger);
        assertDisplayIsAllowed(driver, mDisplay11ForPassenger);
        assertDisplayIsReassigned(passenger, mDisplay0ForDriver, mDisplay10ForPassenger);
        assertDisplayIsAllowed(passenger, mDisplay10ForPassenger);
        assertDisplayIsAllowed(passenger, mDisplay11ForPassenger);
    }

    @Test
    public void testEmbeddedActivityCanLaunchOnVirtualDisplay() {
        // The launch request comes from the Activity in Virtual display.
        DisplayContent dc = mRootWindowContainer.getDisplayContentOrCreate(VIRTUAL_DISPLAY_ID_2);
        when(mActivityRecordSource.getDisplayContent()).thenReturn(dc);
        mActivityRecordSource.mDisplayContent = dc;
        mActivityRecordActivity = buildActivityRecord("testPackage", "testActivity");
        mActivityRecordActivity.info.flags = ActivityInfo.FLAG_ALLOW_EMBEDDED;

        // ATM will launch the Activity in the source display, since no display is assigned.
        assertNoDisplayIsAssigned(UserHandle.USER_SYSTEM);
    }

    @Test
    public void testNonEmbeddedActivityWithExistingTaskDoesNotChangeDisplay() {
        // The launch request comes from the Activity in Virtual display.
        DisplayContent dc = mRootWindowContainer.getDisplayContentOrCreate(VIRTUAL_DISPLAY_ID_2);
        when(mActivityRecordSource.getDisplayContent()).thenReturn(dc);
        mActivityRecordSource.mDisplayContent = dc;
        mActivityRecordActivity = buildActivityRecord("testPackage", "testActivity");
        // No setting of FLAG_ALLOW_EMBEDDED and mTask.

        assertNoDisplayIsAssigned(UserHandle.USER_SYSTEM);
    }

    @Test
    public void testNonEmbeddedActivityWithNewTaskMoviesToDefaultDisplay() {
        // The launch request comes from the Activity in Virtual display.
        DisplayContent dc = mRootWindowContainer.getDisplayContentOrCreate(VIRTUAL_DISPLAY_ID_2);
        when(mActivityRecordSource.getDisplayContent()).thenReturn(dc);
        mActivityRecordSource.mDisplayContent = dc;
        mActivityRecordActivity = buildActivityRecord("testPackage", "testActivity");
        // No setting of FLAG_ALLOW_EMBEDDED.
        mTask = null;  // ATM will assign 'null' to 'task' argument for new task case.

        mCurrentParams.mPreferredTaskDisplayArea = null;
        assertThat(mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, /* options= */ null, /* request= */ null, PHASE_BOUNDS,
                mCurrentParams, mOutParams))
                .isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_DONE);
        assertThat(mOutParams.mPreferredTaskDisplayArea).isEqualTo(mDisplayArea0ForDriver);
    }

    @Test
    public void testSourceDisplayFromProcessDisplayIfAvailable() {
        mActivityRecordActivity = mock(ActivityRecord.class);
        int userId = 108;
        String processName = "processName";
        int processUid = 11;
        when(mActivityRecordActivity.getProcessName())
                .thenReturn(processName);
        when(mActivityRecordActivity.getUid())
                .thenReturn(processUid);
        mModifier.setPassengerDisplays(new int[]{mDisplay11ForPassenger.getDisplayId(),
                mDisplay10ForPassenger.getDisplayId()});
        mModifier.setDisplayAllowListForUser(userId,
                new int[]{mDisplay10ForPassenger.getDisplayId()});
        WindowProcessController controller = mock(WindowProcessController.class);
        when(mActivityTaskManagerService.getProcessController(processName, processUid))
                .thenReturn(controller);
        when(controller.getTopActivityDisplayArea())
                .thenReturn(mDisplayArea10ForPassenger);
        mCurrentParams.mPreferredTaskDisplayArea = null;
        mTask.mUserId = userId;
        int displayId10 = mDisplay10ForPassenger.getDisplayId();
        when(mUserManagerInternal.getUserAssignedToDisplay(displayId10)).thenReturn(userId);

        assertThat(mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, /* options= */ null, /* request= */ null, PHASE_DISPLAY,
                mCurrentParams, mOutParams)).isEqualTo(TaskLaunchParamsModifier.RESULT_DONE);
        assertThat(mOutParams.mPreferredTaskDisplayArea)
                .isEqualTo(mDisplayArea10ForPassenger);
    }

    @Test
    public void testSourceDisplayFromLaunchingDisplayIfAvailable() {
        mActivityRecordActivity = mock(ActivityRecord.class);
        int userId = 108;
        int launchedFromPid = 1324;
        int launchedFromUid = 325;
        when(mActivityRecordActivity.getLaunchedFromPid())
                .thenReturn(launchedFromPid);
        when(mActivityRecordActivity.getLaunchedFromUid())
                .thenReturn(launchedFromUid);
        mModifier.setPassengerDisplays(new int[]{mDisplay11ForPassenger.getDisplayId(),
                mDisplay10ForPassenger.getDisplayId()});
        mModifier.setDisplayAllowListForUser(userId,
                new int[]{mDisplay10ForPassenger.getDisplayId()});
        WindowProcessController controller = mock(WindowProcessController.class);
        when(mActivityTaskManagerService.getProcessController(launchedFromPid, launchedFromUid))
                .thenReturn(controller);
        when(controller.getTopActivityDisplayArea())
                .thenReturn(mDisplayArea10ForPassenger);
        mCurrentParams.mPreferredTaskDisplayArea = null;
        mTask.mUserId = userId;

        assertThat(mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, /* options= */ null, /* request= */ null, PHASE_DISPLAY,
                mCurrentParams, mOutParams)).isEqualTo(TaskLaunchParamsModifier.RESULT_DONE);
        assertThat(mOutParams.mPreferredTaskDisplayArea)
                .isEqualTo(mDisplayArea10ForPassenger);
    }

    @Test
    public void testSourceDisplayFromCallingDisplayIfAvailable() {
        mActivityRecordActivity = mock(ActivityRecord.class);
        int userId = 108;
        ActivityStarter.Request request = fakeRequest();
        mModifier.setPassengerDisplays(new int[]{mDisplay11ForPassenger.getDisplayId(),
                mDisplay10ForPassenger.getDisplayId()});
        mModifier.setDisplayAllowListForUser(userId,
                new int[]{mDisplay10ForPassenger.getDisplayId()});
        WindowProcessController controller = mock(WindowProcessController.class);
        when(mActivityTaskManagerService.getProcessController(request.realCallingPid,
                request.realCallingUid))
                .thenReturn(controller);
        when(controller.getTopActivityDisplayArea())
                .thenReturn(mDisplayArea10ForPassenger);
        mCurrentParams.mPreferredTaskDisplayArea = null;
        mTask.mUserId = userId;
        int displayId10 = mDisplay10ForPassenger.getDisplayId();
        when(mUserManagerInternal.getUserAssignedToDisplay(displayId10)).thenReturn(userId);

        assertThat(mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, /* options= */ null, request, PHASE_DISPLAY, mCurrentParams,
                mOutParams)).isEqualTo(TaskLaunchParamsModifier.RESULT_DONE);
        assertThat(mOutParams.mPreferredTaskDisplayArea)
                .isEqualTo(mDisplayArea10ForPassenger);
    }

    @Test
    public void testSourceDisplayIgnoredIfNotInAllowList() {
        ActivityStarter.Request request = fakeRequest();
        mModifier.setPassengerDisplays(new int[]{mDisplay11ForPassenger.getDisplayId(),
                mDisplay10ForPassenger.getDisplayId()});
        WindowProcessController controller = mock(WindowProcessController.class);
        when(mActivityTaskManagerService.getProcessController(anyString(), anyInt()))
                .thenReturn(controller);
        when(mActivityTaskManagerService.getProcessController(anyInt(), anyInt()))
                .thenReturn(controller);
        when(controller.getTopActivityDisplayArea())
                .thenReturn(mDisplayArea10ForPassenger);
        mCurrentParams.mPreferredTaskDisplayArea = null;
        mTask.mUserId = 10;

        assertThat(mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, /* options= */ null, request, PHASE_DISPLAY, mCurrentParams,
                mOutParams))
                .isEqualTo(TaskLaunchParamsModifier.RESULT_DONE);
        assertThat(mOutParams.mPreferredTaskDisplayArea)
                .isEqualTo(mDisplayArea11ForPassenger);
    }

    @Test
    public void testSetPersistentActivityThrowsExceptionForInvalidDisplayId() {
        ComponentName mapActivity = new ComponentName("testMapPkg", "mapActivity");
        int invalidDisplayId = 999990;

        assertThrows(IllegalArgumentException.class,
                () -> mModifier.setPersistentActivity(mapActivity,
                        invalidDisplayId, DisplayAreaOrganizer.FEATURE_DEFAULT_TASK_CONTAINER));
    }

    @Test
    public void testSetPersistentActivityThrowsExceptionForInvalidFeatureId() {
        ComponentName mapActivity = new ComponentName("testMapPkg", "mapActivity");
        int invalidFeatureId = 999990;

        assertThrows(IllegalArgumentException.class,
                () -> mModifier.setPersistentActivity(mapActivity,
                        DEFAULT_DISPLAY, invalidFeatureId));
    }

    @Test
    public void testPersistentActivityOverridesTDA() {
        ComponentName mapActivityName = new ComponentName("testMapPkg", "mapActivity");
        mActivityRecordActivity = buildActivityRecord(mapActivityName);

        int ret = mModifier.setPersistentActivity(
                mapActivityName, DEFAULT_DISPLAY, FEATURE_MAP_ID);
        assertThat(ret).isEqualTo(CarActivityManager.RESULT_SUCCESS);

        assertDisplayIsAssigned(UserHandle.USER_SYSTEM, mMapTaskDisplayArea);
    }

    @Test
    public void testRemovePersistentActivity() {
        ComponentName mapActivityName = new ComponentName("testMapPkg", "mapActivity");
        mActivityRecordActivity = buildActivityRecord(mapActivityName);

        int ret = mModifier.setPersistentActivity(
                mapActivityName, DEFAULT_DISPLAY, FEATURE_MAP_ID);
        assertThat(ret).isEqualTo(CarActivityManager.RESULT_SUCCESS);
        // Removes the existing persistent Activity assignment.
        ret = mModifier.setPersistentActivity(mapActivityName, DEFAULT_DISPLAY,
                DisplayAreaOrganizer.FEATURE_UNDEFINED);
        assertThat(ret).isEqualTo(CarActivityManager.RESULT_SUCCESS);

        assertNoDisplayIsAssigned(UserHandle.USER_SYSTEM);
    }

    @Test
    public void testRemoveUnknownPersistentActivityThrowsException() {
        ComponentName mapActivity = new ComponentName("testMapPkg", "mapActivity");

        assertThrows(ServiceSpecificException.class,
                () -> mModifier.setPersistentActivity(mapActivity, DEFAULT_DISPLAY,
                        DisplayAreaOrganizer.FEATURE_UNDEFINED));
    }

    @Test
    @EnableFlags(Flags.FLAG_ALIGN_DISPLAY_AREA_RESOLUTION)
    public void testTaskDisplayArea_currentParamsHasDisplay_respectsOptions() {
        mTask.mUserId = 11;
        mModifier.setPassengerDisplays(
                new int[]{PASSENGER_DISPLAY_ID_10, PASSENGER_DISPLAY_ID_11});
        when(mUserManagerInternal.getUserAssignedToDisplay(PASSENGER_DISPLAY_ID_11))
                .thenReturn(11);
        mCurrentParams.mPreferredTaskDisplayArea = mDisplayArea0ForDriver;
        when(mActivityOptions.getLaunchDisplayId()).thenReturn(PASSENGER_DISPLAY_ID_11);

        // ActivityOptions resolves to passenger display 11 which is the same as
        // CarLaunchHandlerMumdPolicy resolves for this passenger.
        // No further modifications to outParams are made, yielding a RESULT_SKIP.
        assertThat(mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null, PHASE_DISPLAY,
                mCurrentParams, mOutParams))
                .isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_SKIP);
        assertThat(mOutParams.mPreferredTaskDisplayArea).isNull();
    }

    @Test
    public void testWindowingMode_forPassengerActivityOptions_updatedInParams() {
        mActivityRecordActivity = mock(ActivityRecord.class);
        int userId = 108;
        int launchedFromPid = 1324;
        int launchedFromUid = 325;
        when(mActivityOptions.getLaunchWindowingMode()).thenReturn(6);
        when(mActivityRecordActivity.getLaunchedFromPid()).thenReturn(launchedFromPid);
        when(mActivityRecordActivity.getLaunchedFromUid()).thenReturn(launchedFromUid);
        mModifier.setPassengerDisplays(new int[]{PASSENGER_DISPLAY_ID_11,
                PASSENGER_DISPLAY_ID_10});
        mModifier.setDisplayAllowListForUser(userId, new int[]{PASSENGER_DISPLAY_ID_10});
        WindowProcessController controller = mock(WindowProcessController.class);
        when(mActivityTaskManagerService.getProcessController(launchedFromPid, launchedFromUid))
                .thenReturn(controller);
        when(controller.getTopActivityDisplayArea()).thenReturn(mDisplayArea10ForPassenger);
        mCurrentParams.mPreferredTaskDisplayArea = null;
        mTask.mUserId = 108;

        assertThat(mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams, mOutParams))
                .isEqualTo(TaskLaunchParamsModifier.RESULT_DONE);
        assertThat(mOutParams.mPreferredTaskDisplayArea).isEqualTo(mDisplayArea10ForPassenger);
        assertThat(mOutParams.mWindowingMode).isEqualTo(6);
    }

    @Test
    public void testWindowingMode_matchesTargetTda_resetsToUndefined() {
        int userId = 100;
        mModifier.setPassengerDisplays(new int[]{PASSENGER_DISPLAY_ID_10});
        mModifier.setDisplayAllowListForUser(userId, new int[]{PASSENGER_DISPLAY_ID_10});
        mTask.mUserId = userId;

        // Target TDA has FULLSCREEN mode
        spyOn(mDisplayArea10ForPassenger);
        doReturn(WINDOWING_MODE_FULLSCREEN).when(mDisplayArea10ForPassenger).getWindowingMode();

        // Options request FULLSCREEN mode
        when(mActivityOptions.getLaunchWindowingMode()).thenReturn(WINDOWING_MODE_FULLSCREEN);

        // Current display is different to trigger displayAreaChanged
        mCurrentParams.mPreferredTaskDisplayArea = mDisplayArea0ForDriver;

        mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams, mOutParams);

        // Windowing mode should be reset to UNDEFINED because it matches target TDA
        assertThat(mOutParams.mPreferredTaskDisplayArea).isEqualTo(mDisplayArea10ForPassenger);
        assertThat(mOutParams.mWindowingMode).isEqualTo(WINDOWING_MODE_UNDEFINED);
    }

    @Test
    public void testWindowingMode_nonRootLeafTask_parentInMultiWindow_resetsToUndefined() {
        int userId = 100;
        mModifier.setPassengerDisplays(new int[]{PASSENGER_DISPLAY_ID_10});
        mModifier.setDisplayAllowListForUser(userId, new int[]{PASSENGER_DISPLAY_ID_10});
        mTask.mUserId = userId;

        // Task is a non-root leaf task
        when(mTask.isRootTask()).thenReturn(false);
        Task rootTask = mock(Task.class);
        when(mTask.getRootTask()).thenReturn(rootTask);
        // Parent (root) task is in multi-window mode
        when(rootTask.inMultiWindowMode()).thenReturn(true);

        // Options request FULLSCREEN mode
        when(mActivityOptions.getLaunchWindowingMode()).thenReturn(WINDOWING_MODE_FULLSCREEN);

        // Target TDA has something else (e.g. UNDEFINED) to not trigger the other reset logic
        spyOn(mDisplayArea10ForPassenger);
        doReturn(WINDOWING_MODE_FULLSCREEN).when(mDisplayArea10ForPassenger).getWindowingMode();

        // Current display is different to trigger displayAreaChanged
        mCurrentParams.mPreferredTaskDisplayArea = mDisplayArea0ForDriver;

        mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams, mOutParams);

        // Windowing mode should be reset to UNDEFINED because it's a non-root leaf task
        // with parent in multi-window mode
        assertThat(mOutParams.mPreferredTaskDisplayArea).isEqualTo(mDisplayArea10ForPassenger);
        assertThat(mOutParams.mWindowingMode).isEqualTo(WINDOWING_MODE_UNDEFINED);
    }

    @Test
    public void testVisibleUserStartsButNoOccupantZoneIsAssigned() {
        // We have a Passenger display, but a visible user is started, but not an occupant zone is
        // assigned yet. This happens for Home when a visible user is started.
        mModifier.setPassengerDisplays(
                new int[]{PASSENGER_DISPLAY_ID_10, PASSENGER_DISPLAY_ID_11});
        int visibleUserId = 100;
        when(mUserManagerInternal.getUserAssignedToDisplay(PASSENGER_DISPLAY_ID_11))
                .thenReturn(visibleUserId);
        when(mActivityOptions.getLaunchDisplayId()).thenReturn(PASSENGER_DISPLAY_ID_11);

        // CarLaunchParamsModifier admires the launchDisplayId, not assigning a display.
        assertNoDisplayIsAssigned(visibleUserId);
    }

    @Test
    public void testVisibleUserUsesMainDisplayAsFallback_whenLaunchedOnRandomDisplay() {
        mModifier.setPassengerDisplays(
                new int[]{PASSENGER_DISPLAY_ID_10, PASSENGER_DISPLAY_ID_11});
        int visibleUserId = 100;
        when(mUserManagerInternal.getUserAssignedToDisplay(PASSENGER_DISPLAY_ID_11))
                .thenReturn(visibleUserId);
        when(mUserManagerInternal.getMainDisplayAssignedToUser(visibleUserId))
                .thenReturn(PASSENGER_DISPLAY_ID_11);
        // Try to start Activity on the non-main display.
        when(mActivityOptions.getLaunchDisplayId()).thenReturn(RANDOM_DISPLAY_ID_99);

        // For the visible user, fallbacks to the main display.
        assertDisplayIsAssigned(visibleUserId, mDisplayArea11ForPassenger);
    }

    @Test
    public void testCallerDisplayButNoDisplayIsAssigned() {
        mModifier.setPassengerDisplays(
                new int[]{PASSENGER_DISPLAY_ID_10, OVERLAY_DISPLAY_ID_3});
        final int visibleUserId = 100;
        when(mUserManagerInternal.getUserAssignedToDisplay(OVERLAY_DISPLAY_ID_3))
                .thenReturn(visibleUserId);
        when(mActivityOptions.getCallerDisplayId()).thenReturn(OVERLAY_DISPLAY_ID_3);

        // CarLaunchParamsModifier admires the callerDisplayId, not assigning a display.
        assertNoDisplayIsAssigned(visibleUserId);
    }

    @Test
    public void testVisibleUserUsesMainDisplayAsFallback_whenCallerDisplayIsRandomDisplay() {
        mModifier.setPassengerDisplays(
                new int[]{PASSENGER_DISPLAY_ID_10, PASSENGER_DISPLAY_ID_11});
        final int visibleUserId = 100;
        when(mUserManagerInternal.getUserAssignedToDisplay(PASSENGER_DISPLAY_ID_11))
                .thenReturn(visibleUserId);
        when(mUserManagerInternal.getMainDisplayAssignedToUser(visibleUserId))
                .thenReturn(PASSENGER_DISPLAY_ID_11);
        // Try to start Activity on display that is not assigned to the user.
        when(mActivityOptions.getCallerDisplayId()).thenReturn(RANDOM_DISPLAY_ID_99);

        // For the visible user, fallbacks to the main display.
        assertDisplayIsAssigned(visibleUserId, mDisplayArea11ForPassenger);
    }

    @Test
    public void testDisplayFromSourceButNoDisplayIsAssigned() {
        mModifier.setPassengerDisplays(
                new int[]{PASSENGER_DISPLAY_ID_10, OVERLAY_DISPLAY_ID_3});
        final int visibleUserId = 100;
        when(mUserManagerInternal.getUserAssignedToDisplay(OVERLAY_DISPLAY_ID_3))
                .thenReturn(visibleUserId);
        when(mActivityRecordSource.getDisplayArea()).thenReturn(mDisplayArea3Overlay);

        // CarLaunchParamsModifier admires the display area from source, not assigning a display.
        assertNoDisplayIsAssigned(visibleUserId);
    }

    @Test
    public void testVisibleUserUsesMainDisplayAsFallback_whenDisplayFromSourceIsRandomDisplay() {
        mModifier.setPassengerDisplays(
                new int[]{PASSENGER_DISPLAY_ID_10, PASSENGER_DISPLAY_ID_11});
        final int visibleUserId = 100;
        when(mUserManagerInternal.getUserAssignedToDisplay(PASSENGER_DISPLAY_ID_11))
                .thenReturn(visibleUserId);
        when(mUserManagerInternal.getMainDisplayAssignedToUser(visibleUserId))
                .thenReturn(PASSENGER_DISPLAY_ID_11);
        // Try to start Activity on display that is not assigned to the user.
        when(mActivityRecordSource.getDisplayArea()).thenReturn(mDisplayArea99Random);

        // For the visible user, fallbacks to the main display.
        assertDisplayIsAssigned(visibleUserId, mDisplayArea11ForPassenger);
    }

    private static ActivityStarter.Request fakeRequest() {
        ActivityStarter.Request request = new ActivityStarter.Request();
        request.realCallingPid = 1324;
        request.realCallingUid = 235;
        return request;
    }

    @Test
    @EnableFlags(Flags.FLAG_RESPECT_DISPLAY_PHASE_IN_MODIFIERS)
    public void testOnCalculate_respectDisplayPhase_returnsSkip() {
        mActivityRecordActivity = buildActivityRecord("testPackage", "testActivity");
        mModifier.setLaunchBehaviorForRootTask(mSourceRootTaskToken,
                CarActivityManager.LAUNCH_BEHAVIOR_REPARENT_TO_SOURCE_ROOT_TASK);

        assertThat(mModifier.onCalculate(/* task= */ null, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_DISPLAY, mCurrentParams, mOutParams))
                .isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_SKIP);

        assertThat(mOutParams.mPreferredRootTask).isNull();
    }

    @Test
    @DisableFlags(Flags.FLAG_RESPECT_DISPLAY_PHASE_IN_MODIFIERS)
    public void testOnCalculate_respectDisplayPhaseDisabled_doesNotSkip() {
        mActivityRecordActivity = buildActivityRecord("testPackage", "testActivity");
        mModifier.setLaunchBehaviorForRootTask(mSourceRootTaskToken,
                CarActivityManager.LAUNCH_BEHAVIOR_REPARENT_TO_SOURCE_ROOT_TASK);

        assertThat(mModifier.onCalculate(/* task= */ null, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_DISPLAY, mCurrentParams, mOutParams))
                .isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_DONE);

        assertThat(mOutParams.mPreferredRootTask).isEqualTo(mSourceRootTask);
    }

    @Test
    public void testReparentLaunchBehavior_forNewTask_launchesInSourceRootTask() {
        mActivityRecordActivity = buildActivityRecord("testPackage", "testActivity");
        mModifier.setLaunchBehaviorForRootTask(mSourceRootTaskToken,
                CarActivityManager.LAUNCH_BEHAVIOR_REPARENT_TO_SOURCE_ROOT_TASK);

        assertThat(mModifier.onCalculate(/* task= */ null, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams, mOutParams))
                .isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_DONE);

        assertThat(mOutParams.mPreferredRootTask).isEqualTo(mSourceRootTask);
    }

    @Test
    public void testReparentLaunchBehavior_forExistingTask_reparentsToSourceRootTask() {
        mActivityRecordActivity = buildActivityRecord("testPackage", "testActivity");
        mModifier.setLaunchBehaviorForRootTask(mSourceRootTaskToken,
                CarActivityManager.LAUNCH_BEHAVIOR_REPARENT_TO_SOURCE_ROOT_TASK);

        assertThat(mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams, mOutParams))
                .isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_DONE);

        assertThat(mOutParams.mPreferredRootTask).isEqualTo(mSourceRootTask);
    }

    @Test
    public void testRemainInSourceLaunchBehavior_forNewTask_launchesInSourceRootTask() {
        mActivityRecordActivity = buildActivityRecord("testPackage", "testActivity");
        mModifier.setLaunchBehaviorForRootTask(mSourceRootTaskToken,
                CarActivityManager.LAUNCH_BEHAVIOR_REMAIN_IN_SOURCE_ROOT_TASK);

        assertThat(mModifier.onCalculate(/* task= */ null, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams, mOutParams))
                .isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_DONE);

        assertThat(mOutParams.mPreferredRootTask).isEqualTo(mSourceRootTask);
    }

    @Test
    public void testRemainInSourceLaunchBehavior_forExistingTask_ignoresBehavior() {
        mModifier.setLaunchBehaviorForRootTask(mSourceRootTaskToken,
                CarActivityManager.LAUNCH_BEHAVIOR_REMAIN_IN_SOURCE_ROOT_TASK);

        mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams, mOutParams);

        assertThat(mOutParams.mPreferredRootTask).isNull();
    }

    @Test
    public void testLaunchAdjacentActivity_ignoresRootTaskLaunchBehavior() {
        Intent intent = new Intent();
        intent.addFlags(Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT);
        ActivityStarter.Request request = mock(ActivityStarter.Request.class);
        request.intent = intent;
        mModifier.setLaunchBehaviorForRootTask(mSourceRootTaskToken,
                CarActivityManager.LAUNCH_BEHAVIOR_REPARENT_TO_SOURCE_ROOT_TASK);

        mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, request,
                PHASE_BOUNDS, mCurrentParams, mOutParams);

        assertThat(mOutParams.mPreferredRootTask).isNull();
    }

    @Test
    public void testReparentLaunchBehavior_withSafeRegionBounds() {
        // Setup activity requiring display compat (safe regions)
        Intent intent = getDisplayCompatRequiredActivity();
        mActivityRecordActivity = buildActivityRecord(intent.getComponent(), intent);
        // Setup root task launch behavior
        mModifier.setLaunchBehaviorForRootTask(mSourceRootTaskToken,
                CarActivityManager.LAUNCH_BEHAVIOR_REPARENT_TO_SOURCE_ROOT_TASK);

        // Act
        int result = mModifier.onCalculate(/* task= */ null, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams, mOutParams);

        // Assert
        assertThat(result).isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_DONE);
        assertThat(mOutParams.mPreferredRootTask).isEqualTo(mSourceRootTask);
        assertThat(mOutParams.mNeedsSafeRegionBounds).isTrue();
    }

    @Test
    public void testPersistentActivityOnRootTask_unknownActivity_returnsNull() {
        List<ComponentName> activities = List.of(
                ComponentName.unflattenFromString("com.example.app/com.example.app.MainActivity"),
                ComponentName.unflattenFromString("com.example.app2/com.example.app2.MainActivity")
        );
        mModifier.setPersistentActivityOnRootTask(
                activities, mSourceRootTaskToken, TEST_USER_ID);

        mTask.mUserId = TEST_USER_ID;
        mActivityRecordActivity = buildActivityRecord("com.example.app3",
                "com.example.app3.MainActivity");

        mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams,
                mOutParams);

        assertThat(mOutParams.mPreferredRootTask).isNull();
    }

    @Test
    public void testPersistentActivityOnRootTask_setsPreferredRootTask() {
        List<ComponentName> activities = List.of(
                new ComponentName("com.example.app", "com.example.app.MainActivity"),
                new ComponentName("com.example.app2", "com.example.app2.MainActivity")
        );
        mModifier.setPersistentActivityOnRootTask(
                activities, mSourceRootTaskToken, TEST_USER_ID);

        mTask.mUserId = TEST_USER_ID;
        Task mockRootTask = mockTask(mSourceRootTaskToken,
                DEFAULT_DISPLAY, TEST_USER_ID);
        when(mockRootTask.getTask()).thenReturn(mSourceRootTask);

        mActivityRecordActivity = buildActivityRecord(activities.get(0));
        when(mActivityOptions.getLaunchDisplayId()).thenReturn(DEFAULT_DISPLAY);

        mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams,
                mOutParams);

        assertThat(mOutParams.mPreferredRootTask).isEqualTo(mSourceRootTask);
    }

    @Test
    public void testPersistentActivityOnRootTask_differentLaunchDisplayId_returnsNull() {
        List<ComponentName> activities = List.of(
                ComponentName.unflattenFromString("com.example.app/com.example.app.MainActivity")
        );
        mModifier.setPersistentActivityOnRootTask(
                activities, mSourceRootTaskToken, TEST_USER_ID);

        mTask.mUserId = TEST_USER_ID;
        when(mActivityOptions.getLaunchDisplayId()).thenReturn(PASSENGER_DISPLAY_ID_10);
        when(mSourceRootTask.getTaskDisplayArea()).thenReturn(mDisplayArea0ForDriver);

        mActivityRecordActivity = buildActivityRecord(activities.get(0));

        mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams,
                mOutParams);

        assertThat(mOutParams.mPreferredRootTask).isNull();
    }

    @Test
    public void testPersistentActivityOnRootTask_differentUser_doesNothing() {
        List<ComponentName> activities = List.of(
                ComponentName.unflattenFromString("com.example.app/com.example.app.MainActivity")
        );
        mModifier.setPersistentActivityOnRootTask(
                activities, mSourceRootTaskToken, TEST_USER_ID);

        mTask.mUserId = TEST_USER_ID_2; // Passenger
        when(mSourceRootTask.getTaskDisplayArea()).thenReturn(mDisplayArea0ForDriver);

        mActivityRecordActivity = buildActivityRecord(activities.get(0));

        mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams,
                mOutParams);

        assertThat(mOutParams.mPreferredRootTask).isNull();
    }

    @Test
    public void testPersistentActivityOnRootTask_nullToken_removesAssociation() {
        List<ComponentName> activities1 = List.of(
                new ComponentName("com.example.app", "com.example.app.MainActivity"),
                new ComponentName("com.example.app2", "com.example.app2.MainActivity")
        );
        List<ComponentName> activities2 = List.of(
                new ComponentName("com.example.app3", "com.example.app3.MainActivity"),
                new ComponentName("com.example.app4", "com.example.app4.MainActivity")
        );

        // Setup second root task
        Task mockRootTask2 = mock(Task.class);
        WindowContainer.RemoteToken rootTaskToken2 = new WindowContainer.RemoteToken(mockRootTask2);
        mockRootTask2.mRemoteToken = rootTaskToken2;
        when(mockRootTask2.getTaskDisplayArea()).thenReturn(mDisplayArea0ForDriver);
        when(mockRootTask2.getDisplayId()).thenReturn(DEFAULT_DISPLAY);
        when(mUserManagerInternal.getUserAssignedToDisplay(DEFAULT_DISPLAY))
                .thenReturn(TEST_USER_ID);
        when(mockRootTask2.getTask()).thenReturn(mockRootTask2);

        mTask.mUserId = TEST_USER_ID;
        // First set the association for both
        mModifier.setPersistentActivityOnRootTask(
                activities1, mSourceRootTaskToken, TEST_USER_ID);
        mModifier.setPersistentActivityOnRootTask(
                activities2, rootTaskToken2, TEST_USER_ID);

        // Now remove it for the first list by passing null token
        mModifier.setPersistentActivityOnRootTask(activities1, null, TEST_USER_ID);

        // Act 1: Calculate for first activity
        ActivityRecord activity1 = buildActivityRecord(activities1.get(0));
        LaunchParamsController.LaunchParams outParams1 = new LaunchParamsController.LaunchParams();
        mModifier.onCalculate(mTask, mWindowLayout, activity1,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams,
                outParams1);

        // Act 2: Calculate for second activity
        ActivityRecord activity2 = buildActivityRecord(activities2.get(0));
        LaunchParamsController.LaunchParams outParams2 = new LaunchParamsController.LaunchParams();
        mModifier.onCalculate(mTask, mWindowLayout, activity2,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams,
                outParams2);

        // Assert
        assertThat(outParams1.mPreferredRootTask).isNull();
        assertThat(outParams2.mPreferredRootTask).isEqualTo(mockRootTask2);
    }

    @Test
    public void testCanRouteTheActivity_homeActivity_returnsFalse() {
        ComponentName homeActivity = ComponentName.unflattenFromString(
                "com.example.home/.HomeActivity");

        // Mock RoleManager
        when(mRoleManager.getRoleHoldersAsUser(eq(RoleManager.ROLE_HOME), any(UserHandle.class)))
                .thenReturn(List.of("com.example.home"));

        // Mock PackageManager
        PackageManager mockPackageManager = mock(PackageManager.class);
        when(mContext.getPackageManager()).thenReturn(mockPackageManager);

        List<ResolveInfo> resolveInfos = new ArrayList<>();
        ResolveInfo resolveInfo = new ResolveInfo();
        resolveInfo.activityInfo = new ActivityInfo();
        resolveInfo.activityInfo.packageName = "com.example.home";
        resolveInfo.activityInfo.name = "com.example.home.HomeActivity";
        resolveInfos.add(resolveInfo);

        when(mockPackageManager.queryIntentActivitiesAsUser(
                any(Intent.class), anyInt(), any(UserHandle.class)))
                .thenReturn(resolveInfos);
        try {
            when(mockPackageManager.queryIntentActivitiesAsUser(
                    any(Intent.class), any(PackageManager.ResolveInfoFlags.class),
                    any(UserHandle.class)))
                    .thenReturn(resolveInfos);
        } catch (Throwable t) {
            // Ignore if ResolveInfoFlags is not found or not applicable
        }

        boolean canRoute = mModifier.canRouteTheActivity(homeActivity);

        assertThat(canRoute).isFalse();
    }

    @Test
    public void testDynamicRedirection_toDisplayArea_viaRedirectExtra() {
        when(mDisplay2Virtual.getUniqueId()).thenReturn("virtual:test");
        ActivityStarter.Request request = new ActivityStarter.Request();
        request.intent = new Intent();
        request.intent.putExtra(LAUNCH_REDIRECT_ON_CONTAINER, "virtual:test");
        mTask.mUserId = 10;

        mCurrentParams.mPreferredTaskDisplayArea = null;
        int result = mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, request, PHASE_BOUNDS,
                mCurrentParams, mOutParams);

        assertThat(result).isEqualTo(TaskLaunchParamsModifier.RESULT_DONE);
        assertThat(mOutParams.mPreferredTaskDisplayArea).isEqualTo(mDisplayArea2Virtual);
    }

    @Test
    public void testDynamicRedirection_toRootTask_viaTrampolineExtra() {
        mTaskStackRepository.onRootTaskAppeared("test_root_task", mSourceRootTaskToken);
        Task mockRootTask = mockTask(mSourceRootTaskToken,
                DEFAULT_DISPLAY, UserHandle.USER_SYSTEM);
        when(mockRootTask.getTask()).thenReturn(mSourceRootTask);

        ActivityStarter.Request request = new ActivityStarter.Request();
        request.intent = new Intent();
        request.intent.putExtra(LAUNCH_CONTAINER_FOR_REDIRECTED_LAUNCH, "test_root_task");
        mTask.mUserId = 10;

        mCurrentParams.mPreferredTaskDisplayArea = null;
        int result = mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, request, PHASE_BOUNDS,
                mCurrentParams, mOutParams);

        assertThat(result).isEqualTo(TaskLaunchParamsModifier.RESULT_DONE);
        assertThat(mOutParams.mPreferredRootTask).isEqualTo(mSourceRootTask);
    }

    @Test
    public void testTaskRouting_displayChanged_preferredRootTaskIsDescendant_appliesRootTask() {
        mActivityRecordActivity = buildActivityRecord("testPackage", "testActivity");
        mModifier.setPassengerDisplays(
                new int[]{PASSENGER_DISPLAY_ID_10, PASSENGER_DISPLAY_ID_11});
        int passengerUserId = 100;
        mModifier.setDisplayAllowListForUser(passengerUserId,
                new int[]{PASSENGER_DISPLAY_ID_10});

        mTask.mUserId = passengerUserId;
        when(mMockTask.getUserId()).thenReturn(passengerUserId);

        mCurrentParams.mPreferredTaskDisplayArea = mDisplayArea0ForDriver;

        mModifier.setLaunchBehaviorForRootTask(mSourceRootTaskToken,
                CarActivityManager.LAUNCH_BEHAVIOR_REPARENT_TO_SOURCE_ROOT_TASK);

        when(mSourceRootTask.isDescendantOf(mDisplayArea10ForPassenger)).thenReturn(true);

        int result = mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams, mOutParams);

        assertThat(result).isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_DONE);
        assertThat(mOutParams.mPreferredTaskDisplayArea).isEqualTo(mDisplayArea10ForPassenger);
        assertThat(mOutParams.mPreferredRootTask).isEqualTo(mSourceRootTask);
    }

    @Test
    public void testTaskRouting_displayChanged_preferredRootTaskNotDescendant_ignoresRootTask() {
        mActivityRecordActivity = buildActivityRecord("testPackage", "testActivity");
        mModifier.setPassengerDisplays(
                new int[]{PASSENGER_DISPLAY_ID_10, PASSENGER_DISPLAY_ID_11});
        int passengerUserId = 100;
        mModifier.setDisplayAllowListForUser(passengerUserId,
                new int[]{PASSENGER_DISPLAY_ID_10});

        mTask.mUserId = passengerUserId;
        when(mMockTask.getUserId()).thenReturn(passengerUserId);

        mCurrentParams.mPreferredTaskDisplayArea = mDisplayArea0ForDriver;

        mModifier.setLaunchBehaviorForRootTask(mSourceRootTaskToken,
                CarActivityManager.LAUNCH_BEHAVIOR_REPARENT_TO_SOURCE_ROOT_TASK);

        when(mSourceRootTask.isDescendantOf(mDisplayArea10ForPassenger)).thenReturn(false);

        int result = mModifier.onCalculate(mTask, mWindowLayout, mActivityRecordActivity,
                mActivityRecordSource, mActivityOptions, /* request= */ null,
                PHASE_BOUNDS, mCurrentParams, mOutParams);

        assertThat(result).isEqualTo(LaunchParamsController.LaunchParamsModifier.RESULT_DONE);
        assertThat(mOutParams.mPreferredTaskDisplayArea).isEqualTo(mDisplayArea10ForPassenger);
        assertThat(mOutParams.mPreferredRootTask).isNull();
    }
}

