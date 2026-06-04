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

import android.annotation.Hide;
import android.annotation.NonNull;
import android.car.app.CarActivityManager;
import android.car.builtin.util.Slogf;
import android.car.builtin.window.DisplayAreaOrganizerHelper;
import android.content.ComponentName;
import android.content.Intent;
import android.os.ServiceSpecificException;
import android.util.ArrayMap;
import android.util.Log;
import android.view.Display;

import com.android.car.internal.dep.Trace;
import com.android.car.internal.util.IndentingPrintWriter;
import com.android.internal.annotations.GuardedBy;

/**
 * Handler responsible for routing activities to preferred displays.
 * This includes handling persistent activities mapped to specific task display areas,
 * and resolving redirected launches targeted at specific UI containers.
 */
@Hide
public class CarLaunchHandlerDisplayRouting implements CarLaunchHandler {
    private static final String TAG = "CarDisplayRoutingHndl";
    private static final boolean DBG = Log.isLoggable(TAG, Log.DEBUG);

    private final Object mLock = new Object();
    private final CarLaunchUtils mLaunchUtils;
    private static final String NAMESPACE_KEY = "android.car.systemui.caractivityinterceptor";
    private static final String LAUNCH_CONTAINER_FOR_REDIRECTED_LAUNCH =
            NAMESPACE_KEY + ".launch_container_for_redirected_launch";
    private static final String LAUNCH_REDIRECT_ON_CONTAINER =
            NAMESPACE_KEY + ".launch_redirect_on_container";

    /** key: Activity, value: TaskDisplayArea */
    @GuardedBy("mLock")
    private final ArrayMap<ComponentName, TaskDisplayArea> mPersistentActivities =
            new ArrayMap<>();

    public CarLaunchHandlerDisplayRouting(CarLaunchUtils launchUtils) {
        mLaunchUtils = launchUtils;
    }

    @Override
    public void handleLaunch(@NonNull CarLaunchRequestContext context,
            @NonNull LaunchParamsController.LaunchParams outParams) {

        ComponentName activityName = context.activity() != null
                ? context.activity().mActivityComponent
                : (context.request() != null && context.request().intent != null
                        ? context.request().intent.getComponent() : null);

        if (activityName != null) {
            TaskDisplayArea tda;
            synchronized (mLock) {
                tda = mPersistentActivities.get(activityName);
            }
            if (tda != null) {
                outParams.mPreferredTaskDisplayArea = tda;
                return;
            }
        }

        if (context.request() != null && context.request().intent != null) {
            Intent intent = context.request().intent;
            if (intent.hasExtra(LAUNCH_REDIRECT_ON_CONTAINER)
                    || intent.hasExtra(LAUNCH_CONTAINER_FOR_REDIRECTED_LAUNCH)) {
                String containerName = intent.hasExtra(LAUNCH_REDIRECT_ON_CONTAINER)
                        ? intent.getStringExtra(LAUNCH_REDIRECT_ON_CONTAINER)
                        : intent.getStringExtra(LAUNCH_CONTAINER_FOR_REDIRECTED_LAUNCH);
                int displayId = mLaunchUtils.getLogicalDisplayId(containerName);
                if (displayId != Display.INVALID_DISPLAY) {
                    outParams.mPreferredTaskDisplayArea =
                        mLaunchUtils.getDefaultTaskDisplayAreaOnDisplay(displayId);
                }
            }
        }
    }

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
            TaskDisplayArea tda = mLaunchUtils.findTaskDisplayArea(displayId, featureId);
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

    public ArrayMap<ComponentName, TaskDisplayArea> getPersistentActivities() {
        synchronized (mLock) {
            return new ArrayMap<>(mPersistentActivities);
        }
    }

    public void dump(IndentingPrintWriter writer) {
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
        }
        writer.decreaseIndent();
    }
}
