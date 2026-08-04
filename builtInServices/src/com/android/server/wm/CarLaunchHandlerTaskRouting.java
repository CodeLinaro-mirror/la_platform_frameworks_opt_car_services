/*
 * Copyright (C) 2026 The Android Open Source Project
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

import android.annotation.Hide;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.annotation.UserIdInt;
import android.app.ActivityOptions;
import android.car.app.CarActivityManager;
import android.car.builtin.os.UserManagerHelper;
import android.car.builtin.util.Slogf;
import android.content.ComponentName;
import android.content.Intent;
import android.os.IBinder;
import android.os.RemoteException;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.Log;
import android.util.SparseArray;
import android.view.Display;

import com.android.car.internal.dep.Trace;
import com.android.car.internal.util.IndentingPrintWriter;
import com.android.internal.annotations.GuardedBy;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Handler responsible for routing activities onto preferred or persistent root tasks.
 * It dynamically manages root task launch behaviors (such as reparenting to a source root task
 * or remaining in a source root task) and resolves target root task tokens mapped via
 * CarServiceHelperTaskStackRepository.
 */
@Hide
public class CarLaunchHandlerTaskRouting implements CarLaunchHandler {
    private static final String TAG = "CarTaskRoutingHndl";
    private static final boolean DBG = Log.isLoggable(TAG, Log.DEBUG);

    private final Object mLock = new Object();
    private final CarUserDisplayTopology mDisplayTopology;
    private final CarLaunchUtils mLaunchUtils;
    private final CarServiceHelperTaskStackRepository mTaskStackRepository;

    private static final String NAMESPACE_KEY = "android.car.systemui.caractivityinterceptor";
    private static final String LAUNCH_CONTAINER_FOR_REDIRECTED_LAUNCH =
            NAMESPACE_KEY + ".launch_container_for_redirected_launch";
    private static final String LAUNCH_REDIRECT_ON_CONTAINER =
            NAMESPACE_KEY + ".launch_redirect_on_container";

    @GuardedBy("mLock")
    private final SparseArray<ArrayMap<ComponentName, IBinder>> mActivityToRootTaskMapForUser
            = new SparseArray<>();

    @GuardedBy("mLock")
    private final Set<IBinder> mKnownRootTasks = new ArraySet<>();

    @GuardedBy("mLock")
    private final Map<IBinder, Integer> mRootTaskLaunchBehaviors = new ArrayMap<>();

    public CarLaunchHandlerTaskRouting(CarUserDisplayTopology displayTopology,
            CarLaunchUtils launchUtils,
            CarServiceHelperTaskStackRepository taskStackRepository) {
        mDisplayTopology = displayTopology;
        mLaunchUtils = launchUtils;
        mTaskStackRepository = taskStackRepository;
    }

    @Override
    public void handleLaunch(@NonNull CarLaunchRequestContext context,
            @NonNull LaunchParamsController.LaunchParams outParams) {

        final boolean displayAreaChanged = (outParams.mPreferredTaskDisplayArea != null
                && outParams.mPreferredTaskDisplayArea != context.resolvedOriginalDisplayArea());

        Task preferredRootTask;
        synchronized (mLock) {
            preferredRootTask = getPreferredRootTaskLocked(context.task(),
                    context.source(), context.request());
        }

        if (preferredRootTask == null && context.request() != null
                && context.request().intent != null) {
            Intent intent = context.request().intent;
            if (intent.hasExtra(LAUNCH_REDIRECT_ON_CONTAINER)
                    || intent.hasExtra(LAUNCH_CONTAINER_FOR_REDIRECTED_LAUNCH)) {
                String containerName = intent.hasExtra(LAUNCH_REDIRECT_ON_CONTAINER)
                        ? intent.getStringExtra(LAUNCH_REDIRECT_ON_CONTAINER)
                        : intent.getStringExtra(LAUNCH_CONTAINER_FOR_REDIRECTED_LAUNCH);
                if (mTaskStackRepository != null) {
                    IBinder rootTaskToken = mTaskStackRepository
                            .getLaunchRootTaskToken(containerName);
                    if (rootTaskToken != null) {
                        preferredRootTask = (Task) WindowContainer.fromBinder(
                                rootTaskToken);
                    }
                }
            }
        }

        if (preferredRootTask == null) {
            ComponentName activityName = context.activity() != null
                    ? context.activity().mActivityComponent
                    : (context.request() != null && context.request().intent != null
                            ? context.request().intent.getComponent() : null);
            if (activityName != null) {
                synchronized (mLock) {
                    preferredRootTask = getPersistentRootTask(activityName,
                            context.launchUserId(), context.options());
                }
            }
        }

        // Apply the root task if it aligns with the target display area
        if (preferredRootTask != null) {
            boolean isValidTarget = displayAreaChanged
                    ? preferredRootTask.isDescendantOf(outParams.mPreferredTaskDisplayArea)
                    : true;

            if (isValidTarget) {
                outParams.mPreferredRootTask = preferredRootTask;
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
            return true;
        }
        int rootTaskDisplayId = rootTask.getDisplayId();
        int userIdFromRootTask = mDisplayTopology.getUserForDisplay(rootTaskDisplayId);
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

    public void setPersistentActivityOnRootTask(
            @NonNull List<ComponentName> activities, IBinder rootTaskToken, @UserIdInt int userId) {
        try {
            Trace.beginSection("CarLaunchParamsModifier-setPersistentActivityOnRootTask");
            synchronized (mLock) {
                ArrayMap<ComponentName, IBinder> activityToRootTaskMap =
                        mActivityToRootTaskMapForUser.get(userId);
                if (rootTaskToken == null) {
                    if (activityToRootTaskMap == null) {
                        return;
                    }

                    int activitiesNum = activities.size();
                    for (int i = 0; i < activitiesNum; i++) {
                        activityToRootTaskMap.remove(activities.get(i));
                    }
                    return;
                }

                if (activityToRootTaskMap == null) {
                    activityToRootTaskMap = new ArrayMap<>();
                    mActivityToRootTaskMapForUser.put(userId, activityToRootTaskMap);
                }
                int activitiesNum = activities.size();
                for (int i = 0; i < activitiesNum; i++) {
                    activityToRootTaskMap.put(activities.get(i), rootTaskToken);
                }
                if (!mKnownRootTasks.contains(rootTaskToken)) {
                    removeRootTaskTokenOnDeath(rootTaskToken, userId);
                    mKnownRootTasks.add(rootTaskToken);
                }
            }
        } finally {
            Trace.endSection();
        }
    }

    private void removeRootTaskTokenOnDeath(IBinder rootTaskToken, int userId) {
        try {
            rootTaskToken.linkToDeath(() -> removeRootTaskToken(rootTaskToken, userId),
                    /* flags= */ 0);
        } catch (RemoteException e) {
            throw new RuntimeException(e);
        }
    }

    private void removeRootTaskToken(IBinder rootTaskToken, int userId) {
        synchronized (mLock) {
            mKnownRootTasks.remove(rootTaskToken);
            ArrayMap<ComponentName, IBinder> activityToRootTaskMap =
                    mActivityToRootTaskMapForUser.get(userId);

            Iterator<Map.Entry<ComponentName, IBinder>> iterator =
                    activityToRootTaskMap.entrySet().iterator();
            while (iterator.hasNext()) {
                Map.Entry<ComponentName, IBinder> entry = iterator.next();
                if (entry.getValue().equals(rootTaskToken)) {
                    iterator.remove();
                }
            }
        }
    }

    @GuardedBy("mLock")
    private Task getPersistentRootTask(ComponentName activityName, int userId,
            ActivityOptions options) {
        if (!mLaunchUtils.canRouteTheActivity(activityName, userId)) {
            return null;
        }

        ArrayMap<ComponentName, IBinder> activityToRootTaskMap =
                mActivityToRootTaskMapForUser.get(userId);
        IBinder rootTaskToken = activityToRootTaskMap == null ? null
                : activityToRootTaskMap.get(activityName);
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

    public Map<IBinder, Integer> getRootTaskLaunchBehaviors() {
        synchronized (mLock) {
            ArrayMap<IBinder, Integer> result = new ArrayMap<>();
            result.putAll(mRootTaskLaunchBehaviors);
            return result;
        }
    }

    public void dump(IndentingPrintWriter writer) {
        writer.println("Root Task Launch Behaviors:");
        writer.increaseIndent();
        synchronized (mLock) {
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
        writer.decreaseIndent();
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
}
