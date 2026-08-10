/*
 * Copyright (C) 2022 The Android Open Source Project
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
import static com.android.server.wm.LaunchParamsController.LaunchParamsModifier.PHASE_DISPLAY;
import static com.android.server.wm.LaunchParamsController.LaunchParamsModifier.RESULT_SKIP;
import static com.android.server.wm.LaunchParamsController.LaunchParamsModifier.RESULT_DONE;
import static com.android.server.wm.LaunchParamsController.LaunchParamsModifier.RESULT_CONTINUE;

import android.annotation.Hide;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.annotation.UserIdInt;
import android.app.ActivityOptions;
import android.app.ActivityTaskManager;
import android.car.builtin.util.Slogf;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;
import android.view.Display;

import com.android.car.internal.dep.Trace;
import com.android.car.internal.util.IndentingPrintWriter;
import com.android.internal.annotations.VisibleForTesting;
import com.android.server.wm.LaunchParamsController.DefaultLaunchParamsModifier;
import com.android.server.wm.LaunchParamsController.LaunchParams;
import com.android.window.flags.Flags;

import java.util.ArrayList;
import java.util.List;

/**
 * Class to control the assignment of a display for Car while launching a Activity.
 *
 * <p>This one controls which displays users are allowed to launch.
 * The policy should be passed from car service through
 * {@link com.android.internal.car.ICarServiceHelper} binder interfaces. If no policy is set,
 * this module will not change anything for launch process.</p>
 *
 * <p> The policy can only affect which display passenger users can use. Current user, assumed
 * to be a driver user, is allowed to launch any display always.</p>
 *
  * <p><b>Developer Integration Guide & Pipeline Execution Order:</b></p>
  * This modifier employs a pipeline of specialized, ordered handlers that implement the
  * {@link CarLaunchHandler} interface. The handlers run sequentially in sorted execution order.
  * Each handler computes modifications cumulatively (subsequent handlers can override or add
  * onto the decisions made by earlier ones). Because they execute sequentially, modifications
  * made by earlier handlers are fully visible to and can be inspected by subsequent handlers
  * (enabling cooperative layout and security decisions).
  *
  * <p>Execution order values are defined as follows:</p>
  * <ul>
  *   <li><b>10 (DisplayRouting):</b> Resolves early display routing, like package/activity-mapped
  *       persistent TDAs or container redirection extras.</li>
  *   <li><b>20 (VirtualDisplaySecurity):</b> Validates virtual display security.
  *       Runs *after* routing handlers to sandbox unprivileged background launches.</li>
  *   <li><b>30 (MumdPolicy):</b> Enforces user-to-display profile boundaries. Resolves fallbacks
  *       and redirects passenger launches if a target display is disallowed.</li>
  *   <li><b>40 (TaskRouting):</b> Handles committed/persistent root task mapping,
  *       adjacent launches, and custom task launch behaviors (reparent-to-source,
  *       remain-in-source).</li>
  *   <li><b>50 (SafeRegionBounds):</b> Sets bounds compatibility scaling flags on the
  *       final resolved launch parameters if the targeted app requires scaling.</li>
  * </ul>
  *
  * <p>When registering a new handler via {@code registerHandler()}, developer must:
  * 1. Assign an execution order number corresponding to the logical pipeline dependency.
  * 2. Pass the appropriate phase bitmask (e.g., {@code 1 << PHASE_DISPLAY} or {@code PHASE_BOUNDS})
  * to declare in which layout phase the handler should execute.</p>
 */
@Hide
public final class CarLaunchParamsModifier extends DefaultLaunchParamsModifier {
    private static final String TAG = CarLaunchParamsModifier.class.getSimpleName();
    private static final boolean DBG = Log.isLoggable(TAG, Log.DEBUG);
    private static final int USER_NULL = -10000;

    private final Context mContext;
    private DisplayManager mDisplayManager;
    private ActivityTaskManagerService mAtm;

    private final CarLaunchUserAndDisplayResolver mResolver;
    private final CarUserDisplayTopology mDisplayTopology;
    private final CarLaunchUtils mLaunchUtils;
    private final CarLaunchHandlerDisplayRouting mDisplayRoutingHandler;
    private CarLaunchHandlerTaskRouting mTaskRoutingHandler;
    private CarLaunchHandlerSafeRegionBounds mSafeRegionBoundsHandler;
    private final List<HandlerRegistration> mRegistrations = new ArrayList<>();

    public CarLaunchParamsModifier(Context context) {
        mContext = context;
        mDisplayTopology = new CarUserDisplayTopology();
        mLaunchUtils = new CarLaunchUtils(context);
        mResolver = new CarLaunchUserAndDisplayResolver(mDisplayTopology, mLaunchUtils);
        mDisplayRoutingHandler = new CarLaunchHandlerDisplayRouting(mLaunchUtils);
    }

    public void setDependencies(CarDisplayCompatScaleProvider carDisplayCompatProvider,
            CarServiceHelperTaskStackRepository carServiceHelperTaskStackRepository) {
        mTaskRoutingHandler = new CarLaunchHandlerTaskRouting(mDisplayTopology, mLaunchUtils,
                carServiceHelperTaskStackRepository);
        mSafeRegionBoundsHandler = new CarLaunchHandlerSafeRegionBounds(carDisplayCompatProvider);

        int displayPhaseMask = (1 << PHASE_DISPLAY)
                | (1 << LaunchParamsController.LaunchParamsModifier.PHASE_BOUNDS);
        registerHandler(mDisplayRoutingHandler, 10, displayPhaseMask);
        registerHandler(new CarLaunchHandlerVirtualDisplaySecurity(mLaunchUtils), 20,
                displayPhaseMask);
        registerHandler(new CarLaunchHandlerMumdPolicy(mDisplayTopology, mLaunchUtils),
                30, displayPhaseMask);
        registerHandler(mTaskRoutingHandler, 40,
                1 << LaunchParamsController.LaunchParamsModifier.PHASE_BOUNDS);
        registerHandler(mSafeRegionBoundsHandler, 50,
                1 << LaunchParamsController.LaunchParamsModifier.PHASE_BOUNDS);
    }

    /**
     * Initializes all internal stuffs. This should be called only after ATMS, DisplayManagerService
     * are ready.
     */
    public void init() {
        mAtm = (ActivityTaskManagerService) ActivityTaskManager.getService();
        LaunchParamsController controller = mAtm.mTaskSupervisor.getLaunchParamsController();
        controller.registerModifier(this);
        mDisplayTopology.init(mAtm);
        mLaunchUtils.init(mAtm);

        mDisplayManager = mContext.getSystemService(DisplayManager.class);
        mDisplayManager.registerDisplayListener(mDisplayListener,
                new Handler(Looper.getMainLooper()));
    }

    private void registerHandler(CarLaunchHandler handler, int executionOrder, int phaseMask) {
        mRegistrations.add(new HandlerRegistration(handler, executionOrder, phaseMask));
        mRegistrations.sort(java.util.Comparator.comparingInt(HandlerRegistration::executionOrder));
    }

    record HandlerRegistration(
            CarLaunchHandler handler,
            int executionOrder,
            int phaseMask
    ) {}

    @VisibleForTesting
    final DisplayManager.DisplayListener mDisplayListener =
            new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {
                }

                @Override
                public void onDisplayRemoved(int displayId) {
                    mDisplayTopology.updateProfileUserConfigForDisplayRemoval(displayId);
                }

                @Override
                public void onDisplayChanged(int displayId) {
                }
            };

    public void handleUserVisibilityChanged(int userId, boolean visible) {
        mDisplayTopology.handleUserVisibilityChanged(userId, visible);
    }

    public void handleCurrentUserSwitching(@UserIdInt int newUserId) {
        mDisplayTopology.handleCurrentUserSwitching(newUserId);
    }

    public void handleUserStarting(int startingUser) {
        mDisplayTopology.handleUserStarting(startingUser);
    }

    public void handleUserStopped(@UserIdInt int stoppedUser) {
        mDisplayTopology.handleUserStopped(stoppedUser);
    }

    public void setDisplayAllowListForUser(@UserIdInt int userId, int[] displayIds) {
        mDisplayTopology.setDisplayAllowListForUser(userId, displayIds);
    }

    public void setPassengerDisplays(int[] displayIdsForPassenger) {
        mDisplayTopology.setPassengerDisplays(displayIdsForPassenger);
    }

    @Override
    @Result
    public int onCalculate(@Nullable Task task, @Nullable ActivityInfo.WindowLayout layout,
            @Nullable ActivityRecord activity, @Nullable ActivityRecord source,
            @Nullable ActivityOptions options, @Nullable ActivityStarter.Request request,
            @Phase int phase, LaunchParams currentParams, LaunchParams outParams) {
        Trace.beginSection("CarLaunchParamsModifier-calculate");
        initLogBuilder("CarLaunchParamsModifier", phase, task, activity);
        final int result = calculate(task, layout, activity, source, options, request, phase,
                currentParams, outParams);
        mResult = result;
        outputLog();
        Trace.endSection();
        return result;
    }

    @Result
    private int calculate(@Nullable Task task, @Nullable ActivityInfo.WindowLayout layout,
            @Nullable ActivityRecord activity, @Nullable ActivityRecord source,
            @Nullable ActivityOptions options, @Nullable ActivityStarter.Request request,
            @Phase int phase, LaunchParams currentParams, LaunchParams outParams) {
        int launchUserId = mResolver.resolveUserId(task, activity, request);
        if (launchUserId == USER_NULL) {
            Slogf.w(TAG, "onCalculate, cannot decide user");
            return RESULT_SKIP;
        }

        TaskDisplayArea resolvedOriginalDisplayArea = mResolver.resolveOriginalDisplayArea(
                launchUserId, options, source, currentParams, this::appendLog);

        CarLaunchRequestContext context = new CarLaunchRequestContext(
                task, layout, activity, source, options, request, currentParams,
                launchUserId, resolvedOriginalDisplayArea);

        int activePhaseMask = (1 << phase);
        boolean respectPhaseFlag = Flags.respectDisplayPhaseInModifiers();

        // Legacy Fallback: When the feature flag is disabled, we execute all handlers
        // concurrently across both PHASE_DISPLAY and PHASE_BOUNDS in a single pass.
        if (!respectPhaseFlag) {
            activePhaseMask |= (1 << PHASE_DISPLAY)
                    | (1 << LaunchParamsController.LaunchParamsModifier.PHASE_BOUNDS);
        }

        // Execute the handler registry loop.
        for (int i = 0, size = mRegistrations.size(); i < size; i++) {
            HandlerRegistration reg = mRegistrations.get(i);
            if ((reg.phaseMask() & activePhaseMask) != 0) {
                reg.handler().handleLaunch(context, outParams);
            }
        }

        boolean displayAreaChanged = outParams.mPreferredTaskDisplayArea != null
                && outParams.mPreferredTaskDisplayArea != resolvedOriginalDisplayArea;
        boolean preferredRootTaskApplied = outParams.mPreferredRootTask != null;
        boolean needsSafeRegionApplied = outParams.mNeedsSafeRegionBounds != null
                && outParams.mNeedsSafeRegionBounds;

        if (displayAreaChanged && (!respectPhaseFlag || phase != PHASE_DISPLAY) && options != null
                && options.getLaunchWindowingMode() != WINDOWING_MODE_UNDEFINED) {
            // displayAreaChanged is always true for a launch on passenger display. In order to set
            // the windowing mode correctly, we need to evaluate the requested launch mode against
            // the target display area's windowing mode and override it if necessary to avoid
            // incompatible layouts.
            int launchMode = options.getLaunchWindowingMode();

            final boolean isNonRootLeafTask = task != null && !task.isRootTask();
            if (launchMode == WINDOWING_MODE_FULLSCREEN
                    && isNonRootLeafTask
                    && task.getRootTask() != null
                    && task.getRootTask().inMultiWindowMode()) {
                launchMode = WINDOWING_MODE_UNDEFINED;
            }

            TaskDisplayArea targetTda = outParams.mPreferredTaskDisplayArea;
            if (targetTda != null && launchMode == targetTda.getWindowingMode()
                    && !shouldUpdateExistingTaskWindowingMode(task, launchMode)) {
                outParams.mWindowingMode = WINDOWING_MODE_UNDEFINED;
            } else {
                outParams.mWindowingMode = launchMode;
            }
        }

        final int result;
        if (displayAreaChanged || preferredRootTaskApplied) {
            result = RESULT_DONE;
        } else if (needsSafeRegionApplied) {
            result = RESULT_CONTINUE;
        } else {
            result = RESULT_SKIP;
        }
        return result;
    }

    public CarUserDisplayTopology getDisplayTopology() {
        return mDisplayTopology;
    }

    public CarLaunchUtils getLaunchUtils() {
        return mLaunchUtils;
    }

    public int setPersistentActivity(ComponentName activity, int displayId, int featureId) {
        return mDisplayRoutingHandler.setPersistentActivity(activity, displayId, featureId);
    }

    public void setLaunchBehaviorForRootTask(IBinder rootTaskToken, int behavior) {
        if (mTaskRoutingHandler != null) {
            mTaskRoutingHandler.setLaunchBehaviorForRootTask(rootTaskToken, behavior);
        }
    }

    public void setPersistentActivityOnRootTask(
            @NonNull List<ComponentName> activities, IBinder rootTaskToken, @UserIdInt int userId) {
        if (mTaskRoutingHandler != null) {
            mTaskRoutingHandler.setPersistentActivityOnRootTask(activities, rootTaskToken, userId);
        }
    }

    public void dump(IndentingPrintWriter writer) {
        writer.println(TAG);
        writer.increaseIndent();
        mDisplayRoutingHandler.dump(writer);
        if (mTaskRoutingHandler != null) {
            mTaskRoutingHandler.dump(writer);
        }
        writer.decreaseIndent();
    }

    @VisibleForTesting
    public boolean canRouteTheActivity(ComponentName componentName) {
        int userId = mDisplayTopology.getUserForDisplay(Display.DEFAULT_DISPLAY);
        return mLaunchUtils.canRouteTheActivity(componentName, userId);
    }

    /**
     * Checks if the windowing mode of an existing task should be updated.
     *
     * @param task the task to check
     * @param launchMode the requested launch windowing mode
     * @return {@code true} if the windowing mode should be updated, {@code false} otherwise
     */
    private boolean shouldUpdateExistingTaskWindowingMode(Task task, int launchMode) {
        return task != null
                && task.getRequestedOverrideWindowingMode() != WINDOWING_MODE_UNDEFINED
                && launchMode != task.getRequestedOverrideWindowingMode();
    }
}
