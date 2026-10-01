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
import android.car.builtin.os.UserManagerHelper;
import android.car.builtin.util.Slogf;
import android.car.builtin.view.DisplayHelper;
import android.util.Log;
import android.view.Display;

import java.util.List;

/**
 * Handler responsible for enforcing Multi-User Multi-Display (MUMD) security policies.
 * It restricts passenger activities to their designated displays, resolving user profile
 * fallback display areas when necessary to maintain passenger user boundaries.
 */
@Hide
public class CarLaunchHandlerMumdPolicy implements CarLaunchHandler {
    private static final String TAG = "CarMumdPolicyHndl";
    private static final boolean DBG = Log.isLoggable(TAG, Log.DEBUG);

    private final CarUserDisplayTopology mDisplayTopology;
    private final CarLaunchUtils mLaunchUtils;

    public CarLaunchHandlerMumdPolicy(CarUserDisplayTopology displayTopology,
            CarLaunchUtils launchUtils) {
        mDisplayTopology = displayTopology;
        mLaunchUtils = launchUtils;
    }

    @Override
    public void handleLaunch(@NonNull CarLaunchRequestContext context,
            @NonNull LaunchParamsController.LaunchParams outParams) {

        TaskDisplayArea targetDisplayArea = outParams.mPreferredTaskDisplayArea != null
                ? outParams.mPreferredTaskDisplayArea : context.resolvedOriginalDisplayArea();

        if (targetDisplayArea != null
                && context.launchUserId() == mDisplayTopology.getDriverUser()) {
            return;
        }
        if (context.launchUserId() == UserManagerHelper.USER_SYSTEM) {
            return;
        }
        if (mDisplayTopology.getPassengerDisplays().isEmpty()) {
            return;
        }

        if (targetDisplayArea == null) {
            targetDisplayArea = mLaunchUtils.getDefaultTaskDisplayAreaOnDisplay(
                    Display.DEFAULT_DISPLAY);
        }

        if (targetDisplayArea == null) return;

        Display display = targetDisplayArea.mDisplayContent.getDisplay();
        if ((display.getFlags() & Display.FLAG_PRIVATE) != 0) {
            return;
        }
        if (DisplayHelper.getType(display) == DisplayHelper.TYPE_VIRTUAL) {
            return;
        }

        int userForDisplay = mDisplayTopology.getUserForDisplay(display.getDisplayId());
        if (userForDisplay == context.launchUserId()) {
            // If no original display area was specified and targetDisplayArea defaulted to
            // DEFAULT_DISPLAY, explicitly set it on outParams. Returning without updating
            // outParams would cause ActivityStarter/TaskLaunchParamsModifier to fall back to
            // the top focused display, even if that display belongs to another user.
            if (targetDisplayArea != context.resolvedOriginalDisplayArea()) {
                outParams.mPreferredTaskDisplayArea = targetDisplayArea;
            }
            return;
        }

        // Passenger not allowed on this display, assign fallback and override!
        outParams.mPreferredTaskDisplayArea = getAlternativeDisplayAreaForPassenger(
                context.launchUserId(), context.activity(), context.request());
    }

    @Nullable
    public TaskDisplayArea getAlternativeDisplayAreaForPassenger(int userId,
            @Nullable ActivityRecord activityRecord, @Nullable ActivityStarter.Request request) {
        if (DBG) Slogf.d(TAG, "getAlternativeDisplayAreaForPassenger:%d", userId);
        List<TaskDisplayArea> fallbacks = mLaunchUtils.getFallbackDisplayAreasForActivity(
                activityRecord, request);
        for (int i = 0, size = fallbacks.size(); i < size; ++i) {
            TaskDisplayArea fallbackTda = fallbacks.get(i);
            int userForDisplay = mDisplayTopology.getUserForDisplay(fallbackTda.getDisplayId());
            if (userForDisplay == userId) {
                return fallbackTda;
            }
        }
        return fallbackDisplayAreaForUser(userId);
    }

    @Nullable
    private TaskDisplayArea fallbackDisplayAreaForUser(int userId) {
        int displayIdForUserProfile = mDisplayTopology.getDefaultDisplayForProfileUser(userId);
        if (displayIdForUserProfile != Display.INVALID_DISPLAY) {
            return mLaunchUtils.getDefaultTaskDisplayAreaOnDisplay(displayIdForUserProfile);
        }
        int displayId = mDisplayTopology.getMainDisplayAssignedToUser(userId);
        if (displayId != Display.INVALID_DISPLAY) {
            return mLaunchUtils.getDefaultTaskDisplayAreaOnDisplay(displayId);
        }

        List<Integer> passengerDisplays = mDisplayTopology.getPassengerDisplays();
        if (!passengerDisplays.isEmpty()) {
            displayId = passengerDisplays.get(0);
            if (DBG) {
                Slogf.d(TAG, "fallbackDisplayAreaForUser: userId=%d, displayId=%d",
                        userId, displayId);
            }
            return mLaunchUtils.getDefaultTaskDisplayAreaOnDisplay(displayId);
        }
        return null;
    }
}
