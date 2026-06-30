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

import static com.android.server.wm.LaunchParamsUtil.getDisplayAreaFromCurrentParams;
import static com.android.server.wm.LaunchParamsUtil.getDisplayAreaFromOption;
import static com.android.server.wm.LaunchParamsUtil.getDisplayAreaFromSource;
import static com.android.server.wm.LaunchParamsUtil.getDisplayFromCaller;
import static com.android.server.wm.LaunchParamsUtil.getDisplayFromOption;
import static com.android.server.wm.LaunchParamsUtil.getPreferredDisplayAreaFromOptions;

import android.annotation.Hide;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.ActivityOptions;

import com.android.window.flags.Flags;

import java.util.function.Consumer;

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
            @NonNull LaunchParamsController.LaunchParams currentParams,
            @NonNull Consumer<String> logger) {
        final ActivityTaskManagerService atms = mLaunchUtils.getAtmService();
        TaskDisplayArea displayArea;
        if (Flags.alignDisplayAreaResolution()) {
            displayArea = getPreferredDisplayAreaFromOptions(atms, options, logger);
            if (displayArea != null) {
                return displayArea;
            }
        } else {
            displayArea = getDisplayAreaFromCurrentParams(currentParams);
            if (displayArea != null) {
                logger.accept("display-area-from-current-params=" + displayArea);
                return displayArea;
            }

            displayArea = getDisplayAreaFromOption(options);
            if (displayArea != null) {
                logger.accept("display-area-token-from-option=" + displayArea);
                return displayArea;
            }

            displayArea = getDisplayFromOption(atms, options);
            if (displayArea != null) {
                logger.accept("display-from-option=" + options.getLaunchDisplayId());
                return displayArea;
            }
        }

        displayArea = getDisplayAreaFromSource(source, /* task= */ null);
        if (isDisplayOwnedByUser(displayArea, launchUserId)) {
            logger.accept("display-area-from-user-" + launchUserId
                    + "-source=" + displayArea);
            return displayArea;
        }

        displayArea = getDisplayFromCaller(atms, options);
        if (isDisplayOwnedByUser(displayArea, launchUserId)) {
            logger.accept("display-from-user-" + launchUserId + "-caller=" + displayArea);
            return displayArea;
        }

        return null;
    }

    private boolean isDisplayOwnedByUser(@Nullable TaskDisplayArea displayArea, int userId) {
        return displayArea != null
                && userId == mDisplayTopology.getUserForDisplay(displayArea.getDisplayId());
    }
}
