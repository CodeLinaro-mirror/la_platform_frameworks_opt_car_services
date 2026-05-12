/*
 * Copyright (C) 2023 The Android Open Source Project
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

import static android.view.Display.DEFAULT_DISPLAY;
import static android.view.Display.INVALID_DISPLAY;

import android.annotation.NonNull;
import android.annotation.SystemApi;
import android.app.ActivityOptions;
import android.app.role.RoleManager;
import android.car.builtin.util.Slogf;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.UserHandle;
import android.util.ArrayMap;
import android.util.ArraySet;
import android.util.Log;
import android.util.SparseArray;

import com.android.car.internal.dep.Trace;
import com.android.car.internal.util.IndentingPrintWriter;
import com.android.internal.annotations.GuardedBy;
import com.android.internal.annotations.VisibleForTesting;

import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Implementation of {@link CarActivityInterceptorUpdatable}.
 *
 * @hide
 */
@SystemApi(client = SystemApi.Client.MODULE_LIBRARIES)
public final class CarActivityInterceptorUpdatableImpl implements CarActivityInterceptorUpdatable {
    public static final String TAG = CarActivityInterceptorUpdatableImpl.class.getSimpleName();
    private static final boolean DBG = Slogf.isLoggable(TAG, Log.DEBUG);

    private final Object mLock = new Object();

    @GuardedBy("mLock")
    @NonNull
    private final SparseArray<CarActivityInterceptorUpdatable> mInterceptors = new SparseArray<>();

    @NonNull
    private final RoleManager mRoleManager;
    private final Context mContext;
    private final CarActivityRoutingHelper mRoutingHelper;

    public CarActivityInterceptorUpdatableImpl(@NonNull Context context,
            @NonNull CarActivityInterceptorInterface builtInInterface,
            CarActivityRoutingHelper routingHelper) {
        mRoleManager = context.getSystemService(RoleManager.class);
        mContext = context;
        mRoutingHelper = routingHelper;
    }

    @Override
    public ActivityInterceptResultWrapper onInterceptActivityLaunch(
            ActivityInterceptorInfoWrapper info) {
        if (info.getIntent() == null) {
            return null;
        }
        ComponentName componentName = info.getIntent().getComponent();
        beginTraceSection("CarActivityInterceptor-onInterceptActivityLaunch: "
                + componentName);

        if (!mRoutingHelper.canRouteTheActivity(componentName, info.getUserId())) {
            Trace.endSection();
            return null;
        }

        synchronized (mLock) {
            for (int i = 0; i < mInterceptors.size(); i++) {
                CarActivityInterceptorUpdatable interceptor = mInterceptors.valueAt(i);
                ActivityInterceptResultWrapper result = interceptor.onInterceptActivityLaunch(info);
                if (result != null) {
                    Trace.endSection();
                    return result;
                }
            }
        }

        Trace.endSection();
        return null;
    }


    /**
     * Register a {@link CarActivityInterceptorUpdatable} at the given index
     *
     * @param index the index at which the interceptor will get called.
     * lower numbers have higher priority. It cannot be negative.
     */
    public void registerInterceptor(int index,
            @NonNull CarActivityInterceptorUpdatable interceptor) {
        synchronized (mLock) {
            if (mInterceptors.contains(index)) {
                throw new IllegalArgumentException("Another interceptor is registered at index: "
                        + index);
            }
            mInterceptors.put(index, interceptor);
        }
    }

    /**
     * Unregisters a {@link CarActivityInterceptorUpdatable}
     */
    public void unregisterInterceptor(int index) {
        synchronized (mLock) {
            if (!mInterceptors.contains(index)) {
                throw new IllegalArgumentException(
                        "No interceptor is registered at index: " + index);
            }
            mInterceptors.remove(index);
        }
    }



    private void beginTraceSection(String sectionName) {
        // Traces can only have max 127 characters
        Trace.beginSection(sectionName.substring(0, Math.min(sectionName.length(), 127)));
    }



    /**
     * Dump {code CarActivityInterceptorUpdatableImpl#mActivityToRootTaskMap}
     */
    public void dump(IndentingPrintWriter writer) {
        writer.println(TAG);
        writer.increaseIndent();

        writer.println("Activity interceptors:");
        writer.increaseIndent();
        synchronized (mLock) {
            if (mInterceptors.size() == 0) {
                writer.println("No registered activity interceptors.");
            } else {
                for (int i = 0; i < mInterceptors.size(); i++) {
                    CarActivityInterceptorUpdatable interceptor = mInterceptors.valueAt(i);
                    writer.println("Interceptor " + interceptor + " is registered at index " + i);
                }
            }
        }
        writer.decreaseIndent();
        writer.decreaseIndent();
    }
}
