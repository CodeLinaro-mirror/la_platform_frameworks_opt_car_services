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

import android.annotation.NonNull;
import android.annotation.SystemApi;
import android.app.role.RoleManager;
import android.car.builtin.util.Slogf;
import android.car.builtin.view.DisplayHelper;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.hardware.display.DisplayManager;
import android.os.UserHandle;
import android.util.Log;
import android.view.Display;

import java.util.List;
import java.util.Objects;

/**
 * Helper class to check if an activity can be routed.
 * Used by both CarActivityInterceptor and CarLaunchParamsModifier.
 */
@SystemApi(client = SystemApi.Client.MODULE_LIBRARIES)
public final class CarActivityRoutingHelper {
    private static final String TAG = "CarActRoutingHelper";
    private static final boolean DBG = Log.isLoggable(TAG, Log.DEBUG);

    private final Context mContext;
    private final RoleManager mRoleManager;
    private final DisplayManager mDisplayManager;

    public CarActivityRoutingHelper(@NonNull Context context) {
        mContext = context;
        mRoleManager = context.getSystemService(RoleManager.class);
        mDisplayManager = context.getSystemService(DisplayManager.class);
    }

    /**
     * Checks if the activity can be routed.
     * Home activities are not supported for routing.
     */
    public boolean canRouteTheActivity(ComponentName componentName, int userId) {
        if (componentName == null) {
            Slogf.i(TAG, "componentName is null . Can't route the activity.");
            return false;
        }

        List<String> holders = mRoleManager.getRoleHoldersAsUser(RoleManager.ROLE_HOME,
                UserHandle.of(userId));

        if (holders == null || holders.isEmpty()) {
            Slogf.i(TAG,
                    "No activity with ROLE_HOME is set. Currently don't have sufficient "
                            + "information to route the activity. ");
            return false;
        }

        if (holders.contains(componentName.getPackageName()) && handlesHomeIntent(componentName,
                userId)) {
            Slogf.i(TAG,
                    "Request is asking to route the HOME activity. It is not supported. "
                            + "ComponentName: %s. Current Home activities: %s", componentName,
                    holders);
            return false;
        }

        if (DBG) {
            Slogf.d(TAG,
                    "Request is asking to route ComponentName: %s. Current Home activities: %s.",
                    componentName, holders);
        }
        return true;
    }

    private boolean handlesHomeIntent(ComponentName componentName, int userId) {
        Intent homeIntent = new Intent(Intent.ACTION_MAIN);
        homeIntent.addCategory(Intent.CATEGORY_HOME);
        homeIntent.setPackage(componentName.getPackageName());

        List<ResolveInfo> resolveInfos = mContext.getPackageManager().queryIntentActivitiesAsUser(
                homeIntent, PackageManager.MATCH_DEFAULT_ONLY, UserHandle.of(userId));

        if (resolveInfos == null || resolveInfos.isEmpty()) {
            return false;
        }

        for (ResolveInfo resolveInfo : resolveInfos) {
            if (resolveInfo.activityInfo != null
                    && componentName.getClassName().equals(resolveInfo.activityInfo.name)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Gets the logical display id for a given unique display name.
     */
    public int getLogicalDisplayId(String uniqueDisplayName) {
        if (mDisplayManager == null) {
            Slogf.e(TAG, "DisplayManager is null");
            return Display.INVALID_DISPLAY;
        }
        for (Display display : mDisplayManager.getDisplays()) {
            String displayName = DisplayHelper.getUniqueId(display);
            if (Objects.equals(displayName, uniqueDisplayName)) {
                return display.getDisplayId();
            }
        }
        return Display.INVALID_DISPLAY;
    }
}
