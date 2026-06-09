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
import android.app.role.RoleManager;
import android.car.builtin.util.Slogf;
import android.car.builtin.view.DisplayHelper;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.hardware.display.DisplayManager;
import android.os.UserHandle;
import android.util.Log;
import android.view.Display;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Utility class for Car launch routing logic.
 */
@Hide
public final class CarLaunchUtils {
    private static final String TAG = "CarLaunchUtils";
    private static final boolean DBG = Log.isLoggable(TAG, Log.DEBUG);

    private final Context mContext;
    private final RoleManager mRoleManager;
    private final DisplayManager mDisplayManager;
    private ActivityTaskManagerService mAtm;

    private final ArrayList<TaskDisplayArea> mFallBackDisplayAreaList = new ArrayList<>(3);

    public CarLaunchUtils(@NonNull Context context) {
        mContext = context;
        mRoleManager = context.getSystemService(RoleManager.class);
        mDisplayManager = context.getSystemService(DisplayManager.class);
    }

    public void init(ActivityTaskManagerService atm) {
        mAtm = atm;
    }

    @Nullable
    public TaskDisplayArea getDefaultTaskDisplayAreaOnDisplay(int displayId) {
        if (displayId == Display.INVALID_DISPLAY || mAtm == null) {
            return null;
        }
        DisplayContent dc = mAtm.mRootWindowContainer.getDisplayContentOrCreate(displayId);
        if (dc == null) {
            return null;
        }
        return dc.getDefaultTaskDisplayArea();
    }

    @Nullable
    public TaskDisplayArea findTaskDisplayArea(int displayId, int featureId) {
        if (mAtm == null) return null;
        DisplayContent display = mAtm.mRootWindowContainer.getDisplayContent(displayId);
        if (display == null) {
            return null;
        }
        return display.getItemFromTaskDisplayAreas(
                displayArea -> displayArea.mFeatureId == featureId ? displayArea : null);
    }

    @NonNull
    public List<TaskDisplayArea> getFallbackDisplayAreasForActivity(
            @Nullable ActivityRecord activityRecord, @Nullable Request request) {
        mFallBackDisplayAreaList.clear();
        if (mAtm == null) return mFallBackDisplayAreaList;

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

    ActivityTaskSupervisor getTaskSupervisor() {
        return mAtm.mTaskSupervisor;
    }
}
