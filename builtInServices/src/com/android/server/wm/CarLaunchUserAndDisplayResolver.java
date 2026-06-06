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
import android.annotation.Nullable;
import android.app.ActivityOptions;
import android.view.Display;
import android.window.WindowContainerToken;

@Hide
public class CarLaunchUserAndDisplayResolver {

    private static final int USER_NULL = -10000;
    private final CarUserDisplayTopology mDisplayTopology;
    private final CarLaunchUtils mLaunchUtils;

    public CarLaunchUserAndDisplayResolver(CarUserDisplayTopology displayTopology,
            CarLaunchUtils launchUtils) {
        mDisplayTopology = displayTopology;
        mLaunchUtils = launchUtils;
    }

    public int resolveUserId(@Nullable Task task, @Nullable ActivityRecord activity,
            @Nullable ActivityStarter.Request request) {
        if (task != null) return task.mUserId;
        if (activity != null) return activity.mUserId;
        if (request != null) return request.userId;
        return USER_NULL;
    }

    @Nullable
    public TaskDisplayArea resolveOriginalDisplayArea(int launchUserId,
            @Nullable ActivityOptions options, @Nullable ActivityRecord source,
            @NonNull LaunchParamsController.LaunchParams currentParams) {
        TaskDisplayArea originalDisplayArea = currentParams.mPreferredTaskDisplayArea;

        if (originalDisplayArea == null && options != null) {
            WindowContainerToken daToken = options.getLaunchTaskDisplayArea();
            if (daToken != null) {
                originalDisplayArea = (TaskDisplayArea) WindowContainer.fromBinder(
                        daToken.asBinder());
            }
            if (originalDisplayArea == null) {
                originalDisplayArea = mLaunchUtils.getDefaultTaskDisplayAreaOnDisplay(
                        options.getLaunchDisplayId());
            }
        }
        if (originalDisplayArea == null && source != null) {
            TaskDisplayArea sourceDisplayArea = source.getDisplayArea();
            int sourceDisplayId = sourceDisplayArea == null
                    ? Display.INVALID_DISPLAY : sourceDisplayArea.getDisplayId();
            if (launchUserId == mDisplayTopology.getUserForDisplay(sourceDisplayId)) {
                originalDisplayArea = sourceDisplayArea;
            }
        }
        if (originalDisplayArea == null && options != null) {
            int callerDisplayId = options.getCallerDisplayId();
            if (launchUserId == mDisplayTopology.getUserForDisplay(callerDisplayId)) {
                originalDisplayArea = mLaunchUtils.getDefaultTaskDisplayAreaOnDisplay(
                        callerDisplayId);
            }
        }

        return originalDisplayArea;
    }
}
