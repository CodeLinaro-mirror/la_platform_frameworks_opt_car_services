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

import static com.android.server.wm.ActivityStarter.Request;
import static com.android.server.wm.LaunchParamsController.LaunchParamsModifier.PHASE_DISPLAY;
import static com.android.server.wm.LaunchParamsController.LaunchParamsModifier.RESULT_SKIP;
import static com.android.server.wm.LaunchParamsController.LaunchParamsModifier.RESULT_DONE;
import static com.android.server.wm.LaunchParamsController.LaunchParamsModifier.RESULT_CONTINUE;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.annotation.UserIdInt;
import android.app.ActivityOptions;
import android.app.ActivityTaskManager;
import android.app.role.RoleManager;
import android.car.app.CarActivityManager;
import android.car.builtin.os.UserManagerHelper;
import android.car.builtin.util.Slogf;
import android.car.builtin.view.DisplayHelper;
import android.car.builtin.window.DisplayAreaOrganizerHelper;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.ServiceSpecificException;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.Log;
import android.util.Pair;
import android.util.SparseIntArray;
import android.view.Display;

import com.android.car.internal.dep.Trace;
import com.android.car.internal.util.IndentingPrintWriter;
import com.android.internal.annotations.GuardedBy;
import com.android.internal.annotations.VisibleForTesting;
import com.android.server.LocalServices;
import com.android.server.pm.UserManagerInternal;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
 * @hide
 */
public final class CarLaunchParamsModifier implements LaunchParamsController.LaunchParamsModifier {
    private static final String TAG = CarLaunchParamsModifier.class.getSimpleName();
    private static final boolean DBG = Log.isLoggable(TAG, Log.DEBUG);
    private static final String NAMESPACE_KEY = "android.car.systemui.caractivityinterceptor";
    private static final String LAUNCH_CONTAINER_FOR_REDIRECTED_LAUNCH =
            NAMESPACE_KEY + ".launch_container_for_redirected_launch";
    private static final String LAUNCH_REDIRECT_ON_CONTAINER =
            NAMESPACE_KEY + ".launch_redirect_on_container";
    // Comes from android.os.UserHandle.USER_NULL.
    private static final int USER_NULL = -10000;

    private final Context mContext;
    private final RoleManager mRoleManager;
    private CarDisplayCompatScaleProvider mDisplayCompatProvider;
    private CarServiceHelperTaskStackRepository mTaskStackRepository;
    private CarActivityRoutingHelper mRoutingHelper;

    private DisplayManager mDisplayManager;
    private ActivityTaskManagerService mAtm;

    private final Object mLock = new Object();

    // Always start with USER_SYSTEM as the timing of handleCurrentUserSwitching(USER_SYSTEM) is not
    // guaranteed to be earler than 1st Activity launch.
    @GuardedBy("mLock")
    private int mDriverUser = UserManagerHelper.USER_SYSTEM;

    // TODO: Switch from tracking displays to tracking display areas instead
    /**
     * This one is for holding all passenger (=profile user) displays which are mostly static unless
     * displays are added / removed. Note that {@link #mDisplayToProfileUserMapping} can be empty
     * while user is assigned and that cannot always tell if specific display is for driver or not.
     */
    @GuardedBy("mLock")
    private final ArrayList<Integer> mPassengerDisplays = new ArrayList<>();

    /** key: display id, value: profile user id */
    @GuardedBy("mLock")
    private final SparseIntArray mDisplayToProfileUserMapping = new SparseIntArray();

    /** key: profile user id, value: display id */
    @GuardedBy("mLock")
    private final SparseIntArray mDefaultDisplayForProfileUser = new SparseIntArray();

    /** key: Activity, value: TaskDisplayArea */
    @GuardedBy("mLock")
    private final ArrayMap<ComponentName, TaskDisplayArea> mPersistentActivities =
            new ArrayMap<>();

    @GuardedBy("mLock")
    private final ArrayMap<ComponentName, IBinder> mActivityToRootTaskMap = new ArrayMap<>();

    @GuardedBy("mLock")
    private final Set<IBinder> mKnownRootTasks = new ArraySet<>();

    @GuardedBy("mLock")
    private final Map<IBinder, Integer> mRootTaskLaunchBehaviors = new ArrayMap<>();

    // getFallbackDisplayAreasForActivity() can return the most 3 {@link TaskDisplayArea}.
    private final ArrayList<TaskDisplayArea> mFallBackDisplayAreaList = new ArrayList<>(3);

    public CarLaunchParamsModifier(Context context) {
        mContext = context;
        mRoleManager = context.getSystemService(RoleManager.class);
    }

    public void setDependencies(CarDisplayCompatScaleProvider carDisplayCompatProvider,
            CarServiceHelperTaskStackRepository carServiceHelperTaskStackRepository,
            CarActivityRoutingHelper routingHelper) {
        mDisplayCompatProvider = carDisplayCompatProvider;
        mTaskStackRepository = carServiceHelperTaskStackRepository;
        mRoutingHelper = routingHelper;
    }

    /**
     * Initializes all internal stuffs. This should be called only after ActivityTaskManagerService,
     * DisplayManagerService are ready.
     */
    public void init() {
        mAtm = (ActivityTaskManagerService) ActivityTaskManager.getService();
        LaunchParamsController controller = mAtm.mTaskSupervisor.getLaunchParamsController();
        controller.registerModifier(this);
        mDisplayManager = mContext.getSystemService(DisplayManager.class);
        mDisplayManager.registerDisplayListener(mDisplayListener,
                new Handler(Looper.getMainLooper()));
    }

    /**
     * Checks whether the given activity requires display compat.
     */
    private boolean requiresDisplayCompat(ComponentName launchIntent, int userId) {
        return mDisplayCompatProvider != null && mDisplayCompatProvider
                .requiresDisplayCompat(launchIntent.getPackageName(), userId);
    }

    @VisibleForTesting
    final DisplayManager.DisplayListener mDisplayListener =
            new DisplayManager.DisplayListener() {
                @Override
                public void onDisplayAdded(int displayId) {
                    // ignore. car service should update allowlist.
                }

                @Override
                public void onDisplayRemoved(int displayId) {
                    synchronized (mLock) {
                        mPassengerDisplays.remove(Integer.valueOf(displayId));
                        updateProfileUserConfigForDisplayRemovalLocked(displayId);
                    }
                }

                @Override
                public void onDisplayChanged(int displayId) {
                    // ignore
                }
            };

    @GuardedBy("mLock")
    private void updateProfileUserConfigForDisplayRemovalLocked(int displayId) {
        mDisplayToProfileUserMapping.delete(displayId);
        int i = mDefaultDisplayForProfileUser.indexOfValue(displayId);
        if (i >= 0) {
            mDefaultDisplayForProfileUser.removeAt(i);
        }
    }

    public void handleUserVisibilityChanged(int userId, boolean visible) {
        synchronized (mLock) {
            if (userId != mDriverUser || visible) {
                return;
            }
            int currentOrTargetUserId = getCurrentOrTargetUserId();
            maySwitchCurrentDriver(currentOrTargetUserId);
        }
    }

    private int getCurrentOrTargetUserId() {
        Pair<Integer, Integer> currentAndTargetUserIds =
                mAtm.mAmInternal.getCurrentAndTargetUserIds();
        int currentUserId = currentAndTargetUserIds.first;
        int targetUserId = currentAndTargetUserIds.second;
        int currentOrTargetUserId = targetUserId != USER_NULL ? targetUserId : currentUserId;
        return currentOrTargetUserId;
    }

    /** Notifies user switching. */
    public void handleCurrentUserSwitching(@UserIdInt int newUserId) {
        if (DBG) Slogf.d(TAG, "handleCurrentUserSwitching user=%d", newUserId);
        maySwitchCurrentDriver(newUserId);
    }

    private void maySwitchCurrentDriver(int userId) {
        synchronized (mLock) {
            if (DBG) {
                Slogf.d(TAG, "maySwitchCurrentDriver old=%d, new=%d", mDriverUser, userId);
            }
            if (mDriverUser == userId) {
                return;
            }
            mDriverUser = userId;
            mDefaultDisplayForProfileUser.clear();
            mDisplayToProfileUserMapping.clear();
        }
    }

    /** Notifies user starting. */
    public void handleUserStarting(int startingUser) {
        if (DBG) Slogf.d(TAG, "handleUserStarting user=%d", startingUser);
        // Do nothing
    }

    /** Notifies user stopped. */
    public void handleUserStopped(@UserIdInt int stoppedUser) {
        if (DBG) Slogf.d(TAG, "handleUserStopped user=%d", stoppedUser);
        // Note that the current user is never stopped. It always takes switching into
        // non-current user before stopping the user.
        synchronized (mLock) {
            removeUserFromAllowlistsLocked(stoppedUser);
        }
    }

    @GuardedBy("mLock")
    private void removeUserFromAllowlistsLocked(int userId) {
        for (int i = mDisplayToProfileUserMapping.size() - 1; i >= 0; i--) {
            if (mDisplayToProfileUserMapping.valueAt(i) == userId) {
                mDisplayToProfileUserMapping.removeAt(i);
            }
        }
        mDefaultDisplayForProfileUser.delete(userId);
    }

    /**
     * Sets display allowlist for the {@code userId}. For passenger user, activity will be always
     * launched to a display in the allowlist. If requested display is not in the allowlist, the 1st
     * display in the allowlist will be selected as target display.
     *
     * <p>The allowlist is kept only for profile user. Assigning the current user unassigns users
     * for the given displays.
     */
    public void setDisplayAllowListForUser(@UserIdInt int userId, int[] displayIds) {
        if (DBG) {
            Slogf.d(TAG, "setDisplayAllowlistForUser userId:%d displays:%s",
                    userId, Arrays.toString(displayIds));
        }
        synchronized (mLock) {
            for (int displayId : displayIds) {
                if (!mPassengerDisplays.contains(displayId)) {
                    Slogf.w(TAG, "setDisplayAllowlistForUser called with display:%d"
                            + " not in passenger display list:%s", displayId, mPassengerDisplays);
                    continue;
                }
                if (userId == mDriverUser) {
                    mDisplayToProfileUserMapping.delete(displayId);
                } else {
                    mDisplayToProfileUserMapping.put(displayId, userId);
                }
                // now the display cannot be a default display for other user
                int i = mDefaultDisplayForProfileUser.indexOfValue(displayId);
                if (i >= 0) {
                    mDefaultDisplayForProfileUser.removeAt(i);
                }
            }
            if (displayIds.length > 0) {
                mDefaultDisplayForProfileUser.put(userId, displayIds[0]);
            } else {
                removeUserFromAllowlistsLocked(userId);
            }
        }
    }

    /**
     * Sets displays assigned to passenger. All other displays will be treated as assigned to
     * driver.
     *
     * <p>The 1st display in the array will be considered as a default display to assign
     * for any non-driver user if there is no display assigned for the user. </p>
     */
    public void setPassengerDisplays(int[] displayIdsForPassenger) {
        if (DBG) {
            Slogf.d(TAG, "setPassengerDisplays displays:%s",
                    Arrays.toString(displayIdsForPassenger));
        }
        synchronized (mLock) {
            for (int id : displayIdsForPassenger) {
                mPassengerDisplays.remove(Integer.valueOf(id));
            }
            // handle removed displays
            for (int i = 0; i < mPassengerDisplays.size(); i++) {
                int displayId = mPassengerDisplays.get(i);
                updateProfileUserConfigForDisplayRemovalLocked(displayId);
            }
            mPassengerDisplays.clear();
            mPassengerDisplays.ensureCapacity(displayIdsForPassenger.length);
            for (int id : displayIdsForPassenger) {
                mPassengerDisplays.add(id);
            }
        }
    }

    private boolean isLaunchAdjacent(Request request) {
        return request != null && request.intent != null
                && (request.intent.getFlags() & Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT) != 0;
    }

    @GuardedBy("mLock")
    @Nullable
    private Task getPreferredRootTaskLocked(@Nullable Task task,
            @Nullable ActivityRecord source, @Nullable Request request) {
        if (isLaunchAdjacent(request)) {
            Slogf.i(TAG, "LaunchAdjacent detected, the routing behavior will be altered.");
            return null;
        }
        if (source == null) {
            return null;
        }
        Task sourceTask = source.getTask();
        if (sourceTask == null) {
            return null;
        }
        Task sourceRootTask = sourceTask.getRootTask();
        if (sourceRootTask == null) {
            return null;
        }
        boolean launchLeadsToANewTask = task == null;
        Integer behavior = mRootTaskLaunchBehaviors.get(
                sourceRootTask.mRemoteToken.toWindowContainerToken().asBinder());
        if (behavior == null) {
            return null;
        }
        boolean shouldReparentToSource = behavior
                == CarActivityManager.LAUNCH_BEHAVIOR_REPARENT_TO_SOURCE_ROOT_TASK;
        boolean shouldRemainInSource = launchLeadsToANewTask && behavior
                == CarActivityManager.LAUNCH_BEHAVIOR_REMAIN_IN_SOURCE_ROOT_TASK;
        if (shouldReparentToSource || shouldRemainInSource) {
            Slogf.i(TAG, "Applying root task behavior, preferred root task=%s", sourceRootTask);
            return sourceRootTask;
        }
        return null;
    }

    @Nullable
    private TaskDisplayArea getDefaultTaskDisplayAreaOnDisplay(int displayId) {
        if (displayId == Display.INVALID_DISPLAY) {
            return null;
        }
        DisplayContent dc = mAtm.mRootWindowContainer.getDisplayContentOrCreate(displayId);
        if (dc == null) {
            return null;
        }
        return dc.getDefaultTaskDisplayArea();
    }

    @NonNull
    private List<TaskDisplayArea> getFallbackDisplayAreasForActivity(
            @Nullable ActivityRecord activityRecord, @Nullable Request request) {
        mFallBackDisplayAreaList.clear();

        if (activityRecord != null) {
            WindowProcessController controllerFromLaunchingRecord = mAtm.getProcessController(
                    activityRecord.getLaunchedFromPid(), activityRecord.getLaunchedFromUid());
            TaskDisplayArea displayAreaForLaunchingRecord = controllerFromLaunchingRecord == null
                    ? null : controllerFromLaunchingRecord.getTopActivityDisplayArea();
            if (displayAreaForLaunchingRecord != null) {
                mFallBackDisplayAreaList.add(displayAreaForLaunchingRecord);
            }

            WindowProcessController controllerFromProcess = mAtm.getProcessController(
                    activityRecord.processName, activityRecord.getUid());
            TaskDisplayArea displayAreaForRecord = controllerFromProcess == null ? null
                    : controllerFromProcess.getTopActivityDisplayArea();
            if (displayAreaForRecord != null) {
                mFallBackDisplayAreaList.add(displayAreaForRecord);
            }
        }

        WindowProcessController controllerFromRequest =
                request == null ? null : mAtm.getProcessController(request.realCallingPid,
                        request.realCallingUid);
        TaskDisplayArea displayAreaFromSourceProcess = controllerFromRequest == null ? null
                : controllerFromRequest.getTopActivityDisplayArea();
        if (displayAreaFromSourceProcess != null) {
            mFallBackDisplayAreaList.add(displayAreaFromSourceProcess);
        }
        return mFallBackDisplayAreaList;
    }

    @Nullable
    private TaskDisplayArea findTaskDisplayArea(int displayId, int featureId) {
        DisplayContent display = mAtm.mRootWindowContainer.getDisplayContent(displayId);
        if (display == null) {
            return null;
        }
        return display.getItemFromTaskDisplayAreas(
                displayArea -> displayArea.mFeatureId == featureId ? displayArea : null);
    }

    private int getUserAssignedToDisplay(int displayId) {
        UserManagerInternal umi = LocalServices.getService(UserManagerInternal.class);
        return umi.getUserAssignedToDisplay(displayId);
    }

    private int getMainDisplayAssignedToUser(int userId) {
        UserManagerInternal umi = LocalServices.getService(UserManagerInternal.class);
        return umi.getMainDisplayAssignedToUser(userId);
    }

    /**
     * Calculates {@code outParams} based on the given arguments.
     * See {@code LaunchParamsController.LaunchParamsModifier.onCalculate()} for the detail.
     */
    @Override
    @Result
    public int onCalculate(@Nullable Task task, @Nullable ActivityInfo.WindowLayout layout,
            @Nullable ActivityRecord activity, @Nullable ActivityRecord source,
            ActivityOptions options, @Nullable Request request, int phase,
            LaunchParamsController.LaunchParams currentParams,
            LaunchParamsController.LaunchParams outParams) {
        Trace.beginSection("CarLaunchParamsModifier-calculate");

        // During the display phase, subsequent calculations like bounds and windowing mode
        // are unnecessary for display resolution and can be skipped to optimize performance.
        final boolean isPhaseDisplay = phase == PHASE_DISPLAY
                && com.android.window.flags.Flags.respectDisplayPhaseInModifiers();

        int userId;
        if (task != null) {
            userId = task.mUserId;
        } else if (activity != null) {
            userId = activity.mUserId;
        } else if (request != null) {
            // task and activity could be null when starting via adb shell.
            userId = request.userId;
        } else {
            Slogf.w(TAG, "onCalculate, cannot decide user");
            Trace.endSection();
            return RESULT_SKIP;
        }

        // DisplayArea where user wants to launch the Activity.
        TaskDisplayArea originalDisplayArea = currentParams.mPreferredTaskDisplayArea;
        // DisplayArea where CarLaunchParamsModifier targets to launch the Activity.
        TaskDisplayArea targetDisplayArea = null;
        ComponentName activityName = null;
        if (activity != null) {
            activityName = activity.mActivityComponent;
        } else if (request != null) {
            activityName = request.intent != null ? request.intent.getComponent() : null;
        }
        if (DBG) {
            Slogf.d(TAG, "onCalculate, userId:%d original displayArea:%s activity:%s options:%s",
                    userId, originalDisplayArea, activityName, options);
        }
        decision:
        synchronized (mLock) {
            // If originalDisplayArea is set, respect that before ActivityOptions check.
            if (originalDisplayArea == null && options != null) {
                android.window.WindowContainerToken daToken = options.getLaunchTaskDisplayArea();
                if (daToken != null) {
                    originalDisplayArea = (TaskDisplayArea) WindowContainer.fromBinder(
                            daToken.asBinder());
                }
                if (originalDisplayArea == null) {
                    // If task display area is not specified in options - try launch display id
                    originalDisplayArea = getDefaultTaskDisplayAreaOnDisplay(
                            options.getLaunchDisplayId());
                }
            }
            if (originalDisplayArea == null && source != null) {
                // try the display area of the source
                TaskDisplayArea sourceDisplayArea = source.getDisplayArea();
                int sourceDisplayId = sourceDisplayArea == null
                        ? Display.INVALID_DISPLAY : sourceDisplayArea.getDisplayId();
                if (userId == getUserForDisplayLocked(sourceDisplayId)) {
                    originalDisplayArea = sourceDisplayArea;
                }
            }
            if (originalDisplayArea == null && options != null) {
                // try the caller display id
                int callerDisplayId = options.getCallerDisplayId();
                if (userId == getUserForDisplayLocked(callerDisplayId)) {
                    originalDisplayArea = getDefaultTaskDisplayAreaOnDisplay(
                            callerDisplayId);
                }
            }
            if (mPersistentActivities.containsKey(activityName)) {
                targetDisplayArea = mPersistentActivities.get(activityName);
            }

            if (targetDisplayArea == null && request != null && request.intent != null) {
                Intent intent = request.intent;
                if (intent.hasExtra(LAUNCH_REDIRECT_ON_CONTAINER)
                        || intent.hasExtra(LAUNCH_CONTAINER_FOR_REDIRECTED_LAUNCH)) {
                    String containerName = intent.hasExtra(LAUNCH_REDIRECT_ON_CONTAINER)
                            ? intent.getStringExtra(LAUNCH_REDIRECT_ON_CONTAINER)
                            : intent.getStringExtra(LAUNCH_CONTAINER_FOR_REDIRECTED_LAUNCH);
                    int displayId = mRoutingHelper != null
                            ? mRoutingHelper.getLogicalDisplayId(containerName)
                            : Display.INVALID_DISPLAY;
                    if (displayId != Display.INVALID_DISPLAY) {
                        targetDisplayArea = getDefaultTaskDisplayAreaOnDisplay(displayId);
                    }
                }
            }

            if (targetDisplayArea == null) {
                if (originalDisplayArea == null
                        && task == null // launching as a new task
                        && source != null && !source.mDisplayContent.isTrusted()
                        && (source.info == null
                                || (source.info.flags & ActivityInfo.FLAG_ALLOW_EMBEDDED) == 0)) {
                    if (DBG) {
                        Slogf.d(TAG,
                                "Disallow launch on virtual display for not-embedded activity.");
                    }
                    targetDisplayArea = getDefaultTaskDisplayAreaOnDisplay(
                            Display.DEFAULT_DISPLAY);
                }
            }
            if (targetDisplayArea != null && userId == mDriverUser) {
                // Respect the existing DisplayArea.
                if (DBG) Slogf.d(TAG, "Skip the further check for Driver");
                break decision;
            }
            if (userId == UserManagerHelper.USER_SYSTEM) {
                // This will be only allowed if it has FLAG_SHOW_FOR_ALL_USERS.
                // The flag is not immediately accessible here so skip the check.
                // But other WM policy will enforce it.
                if (DBG) Slogf.d(TAG, "Skip the further check for SystemUser");
                break decision;
            }
            // Now user is a passenger.
            if (mPassengerDisplays.isEmpty()) {
                // No displays for passengers. This could be old user and do not do anything.
                if (DBG) Slogf.d(TAG, "Skip the further check for no PassengerDisplays");
                break decision;
            }
            if (targetDisplayArea == null) {
                if (originalDisplayArea != null) {
                    targetDisplayArea = originalDisplayArea;
                } else {
                    targetDisplayArea = getDefaultTaskDisplayAreaOnDisplay(
                            Display.DEFAULT_DISPLAY);
                }
            }
            Display display = targetDisplayArea.mDisplayContent.getDisplay();
            if ((display.getFlags() & Display.FLAG_PRIVATE) != 0) {
                // private display should follow its own restriction rule.
                if (DBG) Slogf.d(TAG, "Skip the further check for the private display");
                break decision;
            }
            if (DisplayHelper.getType(display) == DisplayHelper.TYPE_VIRTUAL) {
                // TODO(b/132903422) : We need to update this after the bug is resolved.
                // For now, don't change anything.
                if (DBG) Slogf.d(TAG, "Skip the further check for the virtual display");
                break decision;
            }
            int userForDisplay = getUserForDisplayLocked(display.getDisplayId());
            if (userForDisplay == userId) {
                if (DBG) Slogf.d(TAG, "The display is assigned for the user");
                break decision;
            }
            targetDisplayArea = getAlternativeDisplayAreaForPassengerLocked(
                    userId, activity, request);
        }

        // Modify the outParams now and track what all outParams were updated to send the correct
        // result later
        boolean needsSafeRegionApplied = false;
        boolean displayAreaChanged = false;
        boolean preferredRootTaskApplied = false;

        if (!isPhaseDisplay && needsSafeRegionBounds(activity)) {
            outParams.mNeedsSafeRegionBounds = true;
            needsSafeRegionApplied = true;
        }
        if (targetDisplayArea != null && originalDisplayArea != targetDisplayArea) {
            Slogf.i(TAG, "Changed launching display, user:%d requested display area:%s"
                    + " target display area:%s", userId, originalDisplayArea, targetDisplayArea);
            outParams.mPreferredTaskDisplayArea = targetDisplayArea;
            if (!isPhaseDisplay && options != null
                    && options.getLaunchWindowingMode()
                            != android.app.WindowConfiguration.WINDOWING_MODE_UNDEFINED) {
                outParams.mWindowingMode = options.getLaunchWindowingMode();
            }
            displayAreaChanged = true;
        } else if (!isPhaseDisplay) {
            // Reaching here means that all the user boundary checks resulted into the launch
            // resolution on the same display. The task routing for-now only needs to work in such
            // cases.
            // TODO(b/441782369): Handle launch behaviors on different displays belonging to the
            // same user.
            Task preferredRootTask = null;
            synchronized (mLock) {
                preferredRootTask = getPreferredRootTaskLocked(task, source, request);
                if (preferredRootTask == null) {
                    preferredRootTask = getLaunchRedirectRootTask(request);
                }
                if (preferredRootTask == null && activityName != null) {
                    preferredRootTask = getPersistentRootTaskLocked(activityName, userId, options);
                }
            }
            if (preferredRootTask != null) {
                outParams.mPreferredRootTask = preferredRootTask;
                preferredRootTaskApplied = true;
            }
        }

        final int result;
        if (displayAreaChanged || preferredRootTaskApplied) {
            result = RESULT_DONE;
        } else if (needsSafeRegionApplied) {
            // For a launch that doesn't involve overriding display or task, RESULT_SKIP can't be
            // used as that won't apply the safe region that is set in the outParams.
            // Even RESULT_DONE can't be applied as the default LaunchParamsModifier will miss out
            // on applying the default policy.
            result = RESULT_CONTINUE;
        } else {
            result = RESULT_SKIP;
        }
        Trace.endSection();
        return result;
    }

    private boolean needsSafeRegionBounds(ActivityRecord activity) {
        if (activity != null && activity.mActivityComponent != null
                && requiresDisplayCompat(activity.mActivityComponent, activity.mUserId)) {
            if (DBG) {
                Slogf.d(TAG, "Activity:%s needs to be within a safe region",
                        activity.mActivityComponent);
            }
            return true;
        }
        return false;
    }

    @GuardedBy("mLock")
    private int getUserForDisplayLocked(int displayId) {
        int userForDisplay = mDisplayToProfileUserMapping.get(displayId,
                UserManagerHelper.USER_NULL);
        if (userForDisplay != UserManagerHelper.USER_NULL) {
            return userForDisplay;
        }
        return getUserAssignedToDisplay(displayId);
    }

    @GuardedBy("mLock")
    @Nullable
    private TaskDisplayArea getAlternativeDisplayAreaForPassengerLocked(int userId,
            @Nullable ActivityRecord activityRecord, @Nullable Request request) {
        if (DBG) Slogf.d(TAG, "getAlternativeDisplayAreaForPassengerLocked:%d", userId);
        List<TaskDisplayArea> fallbacks = getFallbackDisplayAreasForActivity(
                activityRecord, request);
        for (int i = 0, size = fallbacks.size(); i < size; ++i) {
            TaskDisplayArea fallbackTda = fallbacks.get(i);
            int userForDisplay = getUserForDisplayLocked(fallbackTda.getDisplayId());
            if (userForDisplay == userId) {
                return fallbackTda;
            }
        }
        return fallbackDisplayAreaForUserLocked(userId);
    }

    /**
     * Return a {@link TaskDisplayArea} that can be used if a source display area is
     * not found. First check the default display for the user. If it is absent select
     * the first passenger display if present.  If both are absent return {@code null}
     *
     * @param userId ID of the active user
     * @return {@link TaskDisplayArea} that is recommended when a display area is
     *     not specified
     */
    @GuardedBy("mLock")
    @Nullable
    private TaskDisplayArea fallbackDisplayAreaForUserLocked(@UserIdInt int userId) {
        int displayIdForUserProfile = mDefaultDisplayForProfileUser.get(userId,
                Display.INVALID_DISPLAY);
        if (displayIdForUserProfile != Display.INVALID_DISPLAY) {
            int displayId = mDefaultDisplayForProfileUser.get(userId);
            return getDefaultTaskDisplayAreaOnDisplay(displayId);
        }
        int displayId = getMainDisplayAssignedToUser(userId);
        if (displayId != Display.INVALID_DISPLAY) {
            return getDefaultTaskDisplayAreaOnDisplay(displayId);
        }

        if (!mPassengerDisplays.isEmpty()) {
            displayId = mPassengerDisplays.get(0);
            if (DBG) {
                Slogf.d(TAG, "fallbackDisplayAreaForUserLocked: userId=%d, displayId=%d",
                        userId, displayId);
            }
            return getDefaultTaskDisplayAreaOnDisplay(displayId);
        }
        return null;
    }

    /**
     * See {@link CarActivityManager#setPersistentActivity(android.content.ComponentName,int, int)}
     */
    public int setPersistentActivity(ComponentName activity, int displayId, int featureId) {
        try {
            Trace.beginSection(
                    "CarLaunchParamsModifier-setPersistentActivityOnDisplay: " + displayId);
            if (DBG) {
                Slogf.d(TAG, "setPersistentActivity: activity=%s, displayId=%d, featureId=%d",
                        activity, displayId, featureId);
            }
            if (featureId == DisplayAreaOrganizerHelper.FEATURE_UNDEFINED) {
                synchronized (mLock) {
                    TaskDisplayArea removed = mPersistentActivities.remove(activity);
                    if (removed == null) {
                        throw new ServiceSpecificException(
                                CarActivityManager.ERROR_CODE_ACTIVITY_NOT_FOUND,
                                "Failed to remove " + activity.toShortString());
                    }
                    return CarActivityManager.RESULT_SUCCESS;
                }
            }
            TaskDisplayArea tda = findTaskDisplayArea(displayId, featureId);
            if (tda == null) {
                throw new IllegalArgumentException(
                        "Unknown display=" + displayId + " or feature=" + featureId);
            }
            synchronized (mLock) {
                mPersistentActivities.put(activity, tda);
            }
            return CarActivityManager.RESULT_SUCCESS;
        } finally {
            Trace.endSection();
        }
    }

    /**
     * Dump {@code CarLaunchParamsModifier#mPersistentActivities}
     */
    public void dump(IndentingPrintWriter writer) {
        writer.println(TAG);
        writer.increaseIndent();
        writer.println("Persistent Activities:");
        writer.increaseIndent();
        synchronized (mLock) {
            if (mPersistentActivities.size() == 0) {
                writer.println("No activity persisted on a task display area");
            } else {
                for (int i = 0; i < mPersistentActivities.size(); i++) {
                    TaskDisplayArea taskDisplayArea = mPersistentActivities.valueAt(i);
                    writer.println(
                            "Activity name: " + mPersistentActivities.keyAt(i) + " - Display ID: "
                                    + taskDisplayArea.getDisplayId()
                                    + " , Feature ID: " + taskDisplayArea.mFeatureId);
                }
            }
            writer.decreaseIndent();
            writer.decreaseIndent();
            writer.println("Root Task Launch Behaviors:");
            writer.increaseIndent();
            if (mRootTaskLaunchBehaviors.isEmpty()) {
                writer.println("No root task launch behavior is specified.");
            } else {
                for (Map.Entry<IBinder, Integer> entry : mRootTaskLaunchBehaviors.entrySet()) {
                    IBinder token = entry.getKey();
                    String name = mTaskStackRepository != null
                            ? mTaskStackRepository.getRootTaskName(token) : null;
                    writer.println("Root task id: " + token + " ("
                            + (name != null ? name : "name not found")
                            + "), Behavior: " + launchBehaviorToString(entry.getValue()));
                }
            }
        }
    }

    private static String launchBehaviorToString(int behavior) {
        return switch (behavior) {
            case CarActivityManager.LAUNCH_BEHAVIOR_REPARENT_TO_SOURCE_ROOT_TASK ->
                    "REPARENT_TO_SOURCE_ROOT_TASK";
            case CarActivityManager.LAUNCH_BEHAVIOR_REMAIN_IN_SOURCE_ROOT_TASK ->
                    "REMAIN_IN_SOURCE_ROOT_TASK";
            default -> "DEFAULT";
        };
    }

    /**
     * Sets the launch behavior for a given root task.
     * See {@link android.car.app.CarActivityManager#setLaunchBehaviorForRootTask(IBinder, int)}.
     *
     * @param rootTaskToken The token of the root task.
     * @param behavior The launch behavior to set.
     */
    public void setLaunchBehaviorForRootTask(IBinder rootTaskToken, int behavior) {
        synchronized (mLock) {
            if (behavior == CarActivityManager.LAUNCH_BEHAVIOR_DEFAULT) {
                mRootTaskLaunchBehaviors.remove(rootTaskToken);
            } else {
                mRootTaskLaunchBehaviors.put(rootTaskToken, behavior);
            }
        }
    }

    private static boolean isRootTaskDisplayIdSameAsLaunchDisplayId(Task rootTask,
            ActivityOptions options) {
        if (options == null) {
            return true;
        }
        int launchDisplayId = options.getLaunchDisplayId();
        if (launchDisplayId == Display.INVALID_DISPLAY) {
            if (DBG) {
                Slogf.d(TAG,
                        "The launch display Id of the activity is unset, let it open root task");
            }
            return true;
        }
        int rootTaskDisplayId = rootTask.getDisplayId();
        if (launchDisplayId != rootTaskDisplayId) {
            if (DBG) {
                Slogf.d(TAG,
                        "The launch display Id (%d) of the activity doesn't match"
                                + " the display Id (%d) (which the root task is added in).",
                        launchDisplayId, rootTaskDisplayId);
            }
            return false;
        }
        if (DBG) {
            Slogf.d(TAG, "The launch display Id of the activity is (%d)", launchDisplayId);
        }
        return true;
    }

    @GuardedBy("mLock")
    private boolean isRootTaskUserSameAsActivityUserLocked(Task rootTask, int userIdFromActivity) {
        if (userIdFromActivity == UserManagerHelper.USER_SYSTEM) {
            // System user activity should be allowed to run on any root task
            return true;
        }
        int rootTaskDisplayId = rootTask.getDisplayId();
        int userIdFromRootTask = getUserForDisplayLocked(rootTaskDisplayId);
        if (userIdFromActivity != userIdFromRootTask) {
            if (DBG) {
                Slogf.d(TAG,
                        "The user id of launched activity (%d) doesn't match the user id"
                                + " which the display (which the root task is added in)"
                                + " is assigned to (%d).",
                        userIdFromActivity, userIdFromRootTask);
            }
            return false;
        }
        return true;
    }

    /**
     * Sets the given {@code activities} to be persistent on the root task corresponding to the
     * given {@code rootTaskToken}.
     */
    public void setPersistentActivityOnRootTask(
            @NonNull List<ComponentName> activities, IBinder rootTaskToken) {
        try {
            Trace.beginSection("CarLaunchParamsModifier-setPersistentActivityOnRootTask");
            synchronized (mLock) {
                if (rootTaskToken == null) {
                    int activitiesNum = activities.size();
                    for (int i = 0; i < activitiesNum; i++) {
                        mActivityToRootTaskMap.remove(activities.get(i));
                    }
                    return;
                }

                int activitiesNum = activities.size();
                for (int i = 0; i < activitiesNum; i++) {
                    mActivityToRootTaskMap.put(activities.get(i), rootTaskToken);
                }
                if (!mKnownRootTasks.contains(rootTaskToken)) {
                    // Seeing the token for the first time, set the listener
                    removeRootTaskTokenOnDeath(rootTaskToken);
                    mKnownRootTasks.add(rootTaskToken);
                }
            }
        } finally {
            Trace.endSection();
        }
    }

    private void removeRootTaskTokenOnDeath(IBinder rootTaskToken) {
        try {
            rootTaskToken.linkToDeath(() -> removeRootTaskToken(rootTaskToken), /* flags= */ 0);
        } catch (RemoteException e) {
            throw new RuntimeException(e);
        }
    }

    private void removeRootTaskToken(IBinder rootTaskToken) {
        synchronized (mLock) {
            mKnownRootTasks.remove(rootTaskToken);
            // remove all the persistent activities for this root task token from the map,
            // because the root task itself is removed.
            Iterator<Map.Entry<ComponentName, IBinder>> iterator =
                    mActivityToRootTaskMap.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<ComponentName, IBinder> entry = iterator.next();
                if (entry.getValue().equals(rootTaskToken)) {
                    iterator.remove();
                }
            }
        }
    }

    @Nullable
    private Task getLaunchRedirectRootTask(@Nullable Request request) {
        if (request == null || request.intent == null) {
            return null;
        }
        Intent intent = request.intent;
        if (intent.hasExtra(LAUNCH_REDIRECT_ON_CONTAINER)
                || intent.hasExtra(LAUNCH_CONTAINER_FOR_REDIRECTED_LAUNCH)) {
            String containerName = intent.hasExtra(LAUNCH_REDIRECT_ON_CONTAINER)
                    ? intent.getStringExtra(LAUNCH_REDIRECT_ON_CONTAINER)
                    : intent.getStringExtra(LAUNCH_CONTAINER_FOR_REDIRECTED_LAUNCH);
            if (mTaskStackRepository != null) {
                IBinder rootTaskToken = mTaskStackRepository.getLaunchRootTaskToken(containerName);
                if (rootTaskToken != null) {
                    return (Task) WindowContainer.fromBinder(rootTaskToken);
                }
            }
        }
        return null;
    }

    @GuardedBy("mLock")
    private Task getPersistentRootTaskLocked(ComponentName activityName, int userId,
            ActivityOptions options) {
        if (mRoutingHelper == null || !mRoutingHelper.canRouteTheActivity(activityName, userId)) {
            return null;
        }

        IBinder rootTaskToken = mActivityToRootTaskMap.get(activityName);
        if (rootTaskToken == null) {
            return null;
        }

        Task mappedRootTask = (Task) WindowContainer.fromBinder(rootTaskToken);
        if (mappedRootTask == null) {
            return null;
        }

        if (!isRootTaskUserSameAsActivityUserLocked(mappedRootTask, userId)) {
            return null;
        }

        if (!isRootTaskDisplayIdSameAsLaunchDisplayId(mappedRootTask, options)) {
            return null;
        }

        return mappedRootTask;
    }

    @VisibleForTesting
    public boolean canRouteTheActivity(ComponentName componentName) {
        int userId = getUserAssignedToDisplay(Display.DEFAULT_DISPLAY);
        return mRoutingHelper != null && mRoutingHelper.canRouteTheActivity(componentName, userId);
    }
}
