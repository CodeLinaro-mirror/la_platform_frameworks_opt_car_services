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
package com.android.internal.car;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.app.TaskInfo;
import android.content.ComponentName;
import android.content.pm.ActivityInfo;
import android.util.SparseArray;

import com.android.car.internal.dep.Trace;
import com.android.internal.annotations.GuardedBy;
import com.android.server.wm.ActivityInterceptorCallback;
import com.android.server.wm.CarActivityRoutingHelper;

/**
 * See {@link ActivityInterceptorCallback}.
 *
 * @hide
 */
public final class CarActivityInterceptor implements ActivityInterceptorCallback {
    private static final String TAG = CarActivityInterceptor.class.getSimpleName();

    private final Object mLock = new Object();

    @GuardedBy("mLock")
    @NonNull
    private final SparseArray<ActivityInterceptorCallback> mInterceptors = new SparseArray<>();

    private CarActivityRoutingHelper mRoutingHelper;

    public CarActivityInterceptor() {
    }

    public CarActivityInterceptor(CarActivityRoutingHelper routingHelper) {
        mRoutingHelper = routingHelper;
    }

    /**
     * Initializes the interceptor with the routing helper.
     */
    public void init(CarActivityRoutingHelper routingHelper) {
        mRoutingHelper = routingHelper;
    }

    @Nullable
    @Override
    public ActivityInterceptResult onInterceptActivityLaunch(
            @NonNull ActivityInterceptorInfo info) {
        if (info.getIntent() == null) {
            return null;
        }
        ComponentName componentName = info.getIntent().getComponent();
        beginTraceSection("CarActivityInterceptor-onInterceptActivityLaunch: "
                + componentName);

        try {
            if (mRoutingHelper == null
                    || !mRoutingHelper.canRouteTheActivity(componentName, info.getUserId())) {
                return null;
            }

            synchronized (mLock) {
                for (int i = 0; i < mInterceptors.size(); i++) {
                    ActivityInterceptorCallback interceptor = mInterceptors.valueAt(i);
                    ActivityInterceptResult result = interceptor.onInterceptActivityLaunch(info);
                    if (result != null) {
                        return result;
                    }
                }
            }

            return null;
        } finally {
            Trace.endSection();
        }
    }

    @Override
    public void onActivityLaunched(@NonNull TaskInfo taskInfo, @NonNull ActivityInfo activityInfo,
            @NonNull ActivityInterceptorInfo info) {
        // do nothing
    }

    /**
     * Register a {@link ActivityInterceptorCallback} at the given index
     *
     * @param index the index at which the interceptor will get called.
     * lower numbers have higher priority. It cannot be negative.
     */
    public void registerInterceptor(int index,
            @NonNull ActivityInterceptorCallback interceptor) {
        synchronized (mLock) {
            if (mInterceptors.contains(index)) {
                throw new IllegalArgumentException("Another interceptor is registered at index: "
                        + index);
            }
            mInterceptors.put(index, interceptor);
        }
    }

    /**
     * Unregisters a {@link ActivityInterceptorCallback}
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
        if (sectionName != null) {
            Trace.beginSection(sectionName.substring(0, Math.min(sectionName.length(), 127)));
        }
    }
}
