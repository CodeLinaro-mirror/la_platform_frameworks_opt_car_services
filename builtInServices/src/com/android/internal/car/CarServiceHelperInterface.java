/*
 * Copyright (C) 2021 The Android Open Source Project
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
package com.android.internal.car;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.annotation.SystemApi;
import android.annotation.UserIdInt;
import android.content.ComponentName;
import android.os.IBinder;
import android.os.UserHandle;

import java.io.File;
import java.util.List;

/**
 * Interface implemented by CarServiceHelperService.
 */
@SystemApi(client = SystemApi.Client.MODULE_LIBRARIES)
public interface CarServiceHelperInterface {

    /**
     * Sets safety mode
     */
    void setSafetyMode(boolean safe);

    /**
     * Creates user even when disallowed
     */
    @Nullable
    UserHandle createUserEvenWhenDisallowed(@Nullable String name, @NonNull String userType,
            int flags);

    /**
     * Gets the main display assigned to the user.
     */
    int getMainDisplayAssignedToUser(@UserIdInt int userId);

    /**
     * Gets the full user (i.e., not profile) assigned to the display.
     */
    int getUserAssignedToDisplay(int displayId);

    /**
     * See {@link com.android.server.pm.UserManagerInternal#assignUserToExtraDisplay(int, int)}.
     */
    boolean assignUserToExtraDisplay(@UserIdInt int userId, int displayId);

    /**
     * See {@link com.android.server.pm.UserManagerInternal#unassignUserFromExtraDisplay(int, int)}.
     */
    boolean unassignUserFromExtraDisplay(@UserIdInt int userId, int displayId);

    /** See {@link android.os.UserManager#isVisibleBackgroundUsersEnabled()}. */
    boolean isVisibleBackgroundUsersEnabled();

    /** Returns true if the given displayId is PublicOverlayDisplay's.*/
    boolean isPublicOverlayDisplay(int displayId);

    /** Returns true if the given displayId is PublicVirtualDisplay's*/
    boolean isPublicVirtualDisplay(int displayId);

    /** Returns the owner user id for a given displayId.*/
    int getOwnerUserIdForDisplay(int displayId);

    /**
     * Dumps service stacks
     */
    @Nullable
    File dumpServiceStacks();

    /** Check {@link android.os.Process#setProcessGroup(int, int)}. */
    void setProcessGroup(int pid, int group);

    /** Check {@link android.os.Process#getProcessGroup(int)}. */
    int getProcessGroup(int pid);

    /** Check {@link ActivityManager#startUserInBackgroundVisibleOnDisplay(int, int)}. */
    boolean startUserInBackgroundVisibleOnDisplay(@UserIdInt int userId, int displayId);

    /** Check {@link android.os.Process#setProcessProfile(int, int, String)}. */
    void setProcessProfile(int pid, int uid, @NonNull String profile);

    /**
     * Returns the PID for the AIDL VHAL service.
     *
     * On error, returns {@link com.android.car.internal.common.CommonConstants#INVALID_PID}.
     */
    int fetchAidlVhalPid();

    public void onRootTaskCreated(String name, IBinder rootTaskToken);

    public void onRootTaskAppeared(String name, IBinder rootTaskToken);

    public void onRootTaskVanished(String name);

    /**
     * This method is used to scale the height/width/density of a given package.
     * This is called before initialization of the application context therefore the app will have
     * no idea about the real width/height/density of the device.
     *
     * @param packageName package name of the running application
     * @param userId user id that is running the application
     * @return scaling factor for the given package name. return null if package was not handled.
     */
    @Nullable
    android.content.res.CompatScaleWrapper getCompatScaleForUser(@NonNull String packageName,
            @UserIdInt int userId);

    /**
     * @param packageName package name of the running application
     * @param userId user id that the package is installed for
     * @return true if package requires launching in automotive compatibility mode
     */
    boolean requiresDisplayCompat(@NonNull String packageName, @UserIdInt int userId);

    /**
     * Returns the density scale factor for a given package, user, and display.
     */
    float getDensityScaleFactor(@NonNull String packageName, @UserIdInt int userId, int displayId);

    /**
     * Sets the density scale factor for a given package, user, and display.
     */
    void setDensityScaleFactor(@NonNull String packageName, @UserIdInt int userId, int displayId,
            float densityScaleFactor);

    public void setDisplayAllowlistForUser(int userId, int[] displayIds);

    public void setPassengerDisplays(int[] displayIdsForPassenger);

    public int setPersistentActivity(ComponentName activity, int displayId, int featureId);

    public void setPersistentActivitiesOnRootTask(
            @NonNull List<ComponentName> activities,
            IBinder rootTaskToken,
            @UserIdInt int userId);

    public void setLaunchBehaviorForRootTask(IBinder rootTaskToken, int behavior);
}
