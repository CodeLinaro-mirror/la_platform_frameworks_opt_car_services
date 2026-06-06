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
import android.car.builtin.util.Slogf;
import android.content.ComponentName;
import android.util.Log;

/**
 * Handler responsible for evaluating display compatibility scaling requirements.
 * It sets safe region bounds restrictions on the launch parameters for activities that require
 * compatibility scaling based on the active CarDisplayCompatScaleProvider rules.
 */
@Hide
public class CarLaunchHandlerSafeRegionBounds implements CarLaunchHandler {
    private static final String TAG = "CarSafeBoundsHndl";
    private static final boolean DBG = Log.isLoggable(TAG, Log.DEBUG);

    private final CarDisplayCompatScaleProvider mDisplayCompatProvider;

    public CarLaunchHandlerSafeRegionBounds(CarDisplayCompatScaleProvider displayCompatProvider) {
        mDisplayCompatProvider = displayCompatProvider;
    }

    @Override
    public void handleLaunch(@NonNull CarLaunchRequestContext context,
            @NonNull LaunchParamsController.LaunchParams outParams) {
        if (needsSafeRegionBounds(context.activity())) {
            outParams.mNeedsSafeRegionBounds = true;
        }
    }

    public boolean requiresDisplayCompat(ComponentName launchIntent, int userId) {
        return mDisplayCompatProvider != null && mDisplayCompatProvider
                .requiresDisplayCompat(launchIntent.getPackageName(), userId);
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
}
