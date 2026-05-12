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
package com.android.internal.car.updatable;

import static com.android.car.internal.ExcludeFromCodeCoverageGeneratedReport.DUMP_INFO;
import static com.android.car.internal.SystemConstants.ICAR_SYSTEM_SERVER_CLIENT;
import static com.android.car.internal.common.CommonConstants.CAR_SERVICE_INTERFACE;
import static com.android.car.internal.common.CommonConstants.USER_LIFECYCLE_EVENT_TYPE_SWITCHING;

import android.annotation.NonNull;
import android.annotation.Nullable;
import android.annotation.UserIdInt;
import android.app.ActivityManager;
import android.car.ICar;
import android.car.ICarResultReceiver;
import android.car.builtin.os.UserManagerHelper;
import android.car.builtin.util.EventLogHelper;
import android.car.builtin.util.Slogf;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.hardware.display.DisplayManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemProperties;
import android.os.UserHandle;

import com.android.car.internal.ExcludeFromCodeCoverageGeneratedReport;
import com.android.car.internal.ICarServiceHelper;
import com.android.car.internal.ICarSystemServerClient;
import com.android.car.internal.util.IndentingPrintWriter;
import com.android.internal.annotations.GuardedBy;
import com.android.internal.annotations.Keep;
import com.android.internal.annotations.VisibleForTesting;
import com.android.internal.car.CarServiceHelperInterface;
import com.android.internal.car.CarServiceHelperServiceUpdatable;
import com.android.server.wm.CarActivityInterceptorInterface;
import com.android.server.wm.CarActivityInterceptorUpdatableImpl;
import com.android.server.wm.CarDisplayCompatHelperInterface;
import com.android.server.wm.CarDisplayCompatScaleProviderUpdatableImpl;
import com.android.server.wm.CarLaunchParamsModifierInterface;
import com.android.server.wm.CarLaunchParamsModifierUpdatable;
import com.android.server.wm.CarLaunchParamsModifierUpdatableImpl;
import com.android.server.wm.CarActivityRoutingHelper;
import com.android.server.wm.CarLaunchRedirectActivityInterceptor;
import com.android.server.wm.CarServiceHelperTaskStackRepository;
import com.android.server.wm.MediaTemplateActivityInterceptorForSuspension;

import java.io.File;
import java.io.PrintWriter;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;

/**
 * Implementation of the abstract class CarServiceHelperUpdatable
 */
@Keep
public final class CarServiceHelperServiceUpdatableImpl
        implements CarServiceHelperServiceUpdatable, Executor {

    @VisibleForTesting
    static final String TAG = "CarServiceHelper";

    private static final boolean DBG = false;

    private static final String PROP_RESTART_RUNTIME = "ro.car.recovery.restart_runtime.enabled";

    private static final long CAR_SERVICE_BINDER_CALL_TIMEOUT_MS = 15_000;

    /**
     * Amount of time to wait after a failure to receive a response to the CarService bind request.
     * This is deliberately set to not reconnect immediately after the 15 second bind request
     * timeout since after bind failure with system_server, Car service will self crash which has a
     * 20 second timeout. In order to allow the ANR case to dump, terminate and respawn a new
     * CarService process set this value to be beyond (2 second ((15+7) - 20)) the 20 second.
     * This value will be added to the 15 second time value used by
     * CAR_SERVICE_BINDER_CALL_TIMEOUT_MS
     */
    private static final long CAR_SERVICE_REBIND_CALL_TIME_MS = 7_000;

    private final Runnable mCallbackForCarServiceUnresponsiveness;

    private final Runnable mCallbackForCarServiceNoConnection;

    private final Runnable mCallbackForCarServiceRebind;

    // exit code for
    private static final int STATUS_CODE_To_EXIT = 10;

    private static final String CAR_SERVICE_PACKAGE = "com.android.car";

    private final Context mContext;
    private final Object mLock = new Object();
    @GuardedBy("mLock")
    private ICar mCarServiceBinder;
    @GuardedBy("mLock")
    private boolean mIsCarServiceConnected;

    private final Handler mHandler;
    private final HandlerThread mHandlerThread = new HandlerThread(
            CarServiceHelperServiceUpdatableImpl.class.getSimpleName());

    @VisibleForTesting
    final ICarServiceHelperImpl mHelper = new ICarServiceHelperImpl();

    private final CarServiceConnectedCallback mCarServiceConnectedCallback =
            new CarServiceConnectedCallback();

    private final CarServiceProxy mCarServiceProxy;

    private final CarServiceHelperInterface mCarServiceHelperInterface;

    private final CarLaunchParamsModifierUpdatableImpl mCarLaunchParamsModifierUpdatable;
    private final CarActivityInterceptorUpdatableImpl mCarActivityInterceptorUpdatable;
    private final CarLaunchRedirectActivityInterceptor
            mCarLaunchRedirectActivityInterceptor;
    private final CarServiceHelperTaskStackRepository mTaskStackRepository;
    private CarDisplayCompatScaleProviderUpdatableImpl mCarDisplayCompatScaleProviderUpdatable;

    private ExtraDisplayMonitor mExtraDisplayMonitor;

    /**
     * This constructor is meant to be called using reflection by the builtin service and hence it
     * shouldn't be changed as it is called from the platform with version {@link TIRAMISU}.
     */
    public CarServiceHelperServiceUpdatableImpl(Context context,
            @Nullable Map<String, Object> interfaces) {
        mContext = context;
        mHandlerThread.start();
        mHandler = new Handler(mHandlerThread.getLooper());
        mCarServiceHelperInterface = (CarServiceHelperInterface) interfaces
                .get(CarServiceHelperInterface.class.getSimpleName());
        CarActivityRoutingHelper routingHelper = new CarActivityRoutingHelper(mContext);
        mCarActivityInterceptorUpdatable = new CarActivityInterceptorUpdatableImpl(
                mContext,
                (CarActivityInterceptorInterface) interfaces
                        .get(CarActivityInterceptorInterface.class.getSimpleName()),
                routingHelper);
        mCarDisplayCompatScaleProviderUpdatable =
                new CarDisplayCompatScaleProviderUpdatableImpl(
                    mContext,
                    (CarDisplayCompatHelperInterface) interfaces
                            .get(CarDisplayCompatHelperInterface.class.getSimpleName()));
        mTaskStackRepository = new CarServiceHelperTaskStackRepository();
        mCarLaunchParamsModifierUpdatable = new CarLaunchParamsModifierUpdatableImpl(
                mContext,
                (CarLaunchParamsModifierInterface) interfaces.get(
                        CarLaunchParamsModifierInterface.class.getSimpleName()),
                mCarDisplayCompatScaleProviderUpdatable, mTaskStackRepository,
                routingHelper);
        // Interceptor for the launch of suspended media apps
        mCarActivityInterceptorUpdatable.registerInterceptor(/* index = */ 0,
                new MediaTemplateActivityInterceptorForSuspension());
        mCarActivityInterceptorUpdatable.registerInterceptor(/* index = */ 1,
                mCarDisplayCompatScaleProviderUpdatable);
        // Interceptor for redirecting launch on a private display or a root task
        mCarLaunchRedirectActivityInterceptor =
                new CarLaunchRedirectActivityInterceptor(context, mTaskStackRepository);
        mCarActivityInterceptorUpdatable.registerInterceptor(/* index = */ 2,
                mCarLaunchRedirectActivityInterceptor);
        // carServiceProxy is Nullable because it is not possible to construct carServiceProxy with
        // "this" object in the previous constructor as CarServiceHelperServiceUpdatableImpl has
        // not been fully constructed.
        mCarServiceProxy = (CarServiceProxy) interfaces.getOrDefault(
                CarServiceProxy.class.getSimpleName(), new CarServiceProxy(this));
        mCallbackForCarServiceUnresponsiveness = () -> handleCarServiceUnresponsive();

        if (mCarServiceHelperInterface.isVisibleBackgroundUsersEnabled()) {
            DisplayManager displayManager = mContext.getSystemService(DisplayManager.class);
            mExtraDisplayMonitor = new ExtraDisplayMonitor(
                    displayManager, mHandler, mCarServiceHelperInterface);
        }
        mCallbackForCarServiceNoConnection = () -> handleCarServiceNoConnection();
        mCallbackForCarServiceRebind = () -> bindToCarService();
    }

    private final ServiceConnection mCarServiceConnection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName componentName, IBinder iBinder) {
            if (DBG) Slogf.d(TAG, "onServiceConnected: %s", iBinder);
            handleCarServiceConnection(iBinder);
        }

        @Override
        public void onServiceDisconnected(ComponentName componentName) {
            handleCarServiceCrash();
        }
    };

    @Override
    public void onStart() {
        bindToCarService();
        if (mExtraDisplayMonitor != null) {
            mExtraDisplayMonitor.init();
        }
    }

    @Override // From Executor
    public void execute(Runnable command) {
        mHandler.post(command);
    }

    @Override
    public void onUserRemoved(UserHandle user) {
        mCarServiceProxy.onUserRemoved(user);
    }

    @Override
    public void onFactoryReset(BiConsumer<Integer, Bundle> callback) {
        ICarResultReceiver resultReceiver = new ICarResultReceiver.Stub() {
            @Override
            public void send(int resultCode, Bundle resultData) throws RemoteException {
                callback.accept(resultCode, resultData);

            }
        };
        mCarServiceProxy.onFactoryReset(resultReceiver);
    }

    @Override
    public CarLaunchParamsModifierUpdatable getCarLaunchParamsModifierUpdatable() {
        return mCarLaunchParamsModifierUpdatable;
    }

    @Override
    public CarActivityInterceptorUpdatableImpl getCarActivityInterceptorUpdatable() {
        return mCarActivityInterceptorUpdatable;
    }

    @Override
    public CarDisplayCompatScaleProviderUpdatableImpl
            getCarDisplayCompatScaleProviderUpdatable() {
        return mCarDisplayCompatScaleProviderUpdatable;
    }

    @Override
    public void notifyFocusChanged(int pid, int uid) {
        mCarServiceProxy.notifyFocusChanged(pid, uid);
    }

    @VisibleForTesting
    void handleCarServiceConnection(IBinder iBinder) {
        synchronized (mLock) {
            mIsCarServiceConnected = true;
            if (mCarServiceBinder == ICar.Stub.asInterface(iBinder)) {
                return; // already connected.
            }
            if (DBG) {
                Slogf.d(TAG, "car service binder changed, was %s new: %s", mCarServiceBinder,
                        iBinder);
            }
            mCarServiceBinder = ICar.Stub.asInterface(iBinder);
            Slogf.i(TAG, "**CarService connected**");
        }

        EventLogHelper.writeCarHelperServiceConnected();

        // Post mCallbackForCarServiceUnresponsiveness before setting system server connection
        // because CarService may respond before the sendSetSystemServerConnectionsCall call
        // returns and try to remove mCallbackForCarServiceUnresponsiveness from the handler.
        // Thus, posting this callback after setting system server connection may result in a race
        // condition where the callback is never removed from the handler.
        mHandler.removeCallbacks(mCallbackForCarServiceUnresponsiveness);
        mHandler.postDelayed(mCallbackForCarServiceUnresponsiveness,
                CAR_SERVICE_BINDER_CALL_TIMEOUT_MS);
        mHandler.removeCallbacks(mCallbackForCarServiceNoConnection);
        mHandler.removeCallbacks(mCallbackForCarServiceRebind);

        sendSetSystemServerConnectionsCall();
    }

    @VisibleForTesting
    void handleCarServiceCrash() {
        // Recovery behavior.  Kill the system server and reset
        // everything if enabled by the property.
        boolean restartOnServiceCrash = SystemProperties.getBoolean(PROP_RESTART_RUNTIME, false);
        mHandler.removeCallbacks(mCallbackForCarServiceUnresponsiveness);

        // Run dumpServiceStacks in a separate thread to avoid block.
        CompletableFuture.runAsync(() -> {
            mCarServiceHelperInterface.dumpServiceStacks();
        });

        synchronized (mLock) {
            mIsCarServiceConnected = false;
        }
        if (restartOnServiceCrash) {
            Slogf.w(TAG, "*** CARHELPER KILLING SYSTEM PROCESS: CarService crash");
            Slogf.w(TAG, "*** GOODBYE!");
            Process.killProcess(Process.myPid());
            System.exit(STATUS_CODE_To_EXIT);
        } else {
            Slogf.w(TAG, "*** CARHELPER ignoring: CarService crash");
        }
    }

    private void sendSetSystemServerConnectionsCall() {
        ICar binder;
        synchronized (mLock) {
            binder = mCarServiceBinder;
        }
        try {
            binder.setSystemServerConnections(mHelper, mCarServiceConnectedCallback);
        } catch (RemoteException e) {
            Slogf.w(TAG, e, "RemoteException from car service");
            handleCarServiceCrash();
        } catch (RuntimeException e) {
            Slogf.wtf(TAG, e, "Exception calling setSystemServerConnections");
            throw e;
        }
    }

    private void handleCarServiceUnresponsive() {
        // This should not happen. Calling this method means ICarSystemServerClient binder is not
        // returned after service connection. and CarService has not connected in the given time.
        Slogf.w(TAG, "*** CARHELPER KILLING SYSTEM PROCESS: CarService unresponsive.");
        Slogf.w(TAG, "*** GOODBYE!");
        Process.killProcess(Process.myPid());
        System.exit(STATUS_CODE_To_EXIT);
    }

    private void handleCarServiceNoConnection() {
        synchronized (mLock) {
            if (!mIsCarServiceConnected) {
                Slogf.w(TAG, "CARHELPER failed to get connection from carService - dumping stacks");
                mHandler.removeCallbacks(mCallbackForCarServiceNoConnection);
                mCarServiceHelperInterface.dumpServiceStacks();
                Slogf.w(TAG, "Trying to rebind to CarService after connection failure");
                mHandler.removeCallbacks(mCallbackForCarServiceRebind);
                mHandler.postDelayed(mCallbackForCarServiceRebind,
                        CAR_SERVICE_REBIND_CALL_TIME_MS);
            }
        }
    }

    private void bindToCarService() {
        Intent intent = new Intent(CAR_SERVICE_INTERFACE).setPackage(CAR_SERVICE_PACKAGE);
        Context userContext = mContext.createContextAsUser(UserHandle.SYSTEM, /* flags= */ 0);
        mHandler.removeCallbacks(mCallbackForCarServiceNoConnection);
        mHandler.postDelayed(mCallbackForCarServiceNoConnection,
                CAR_SERVICE_BINDER_CALL_TIMEOUT_MS);
        if (!userContext.bindService(
                intent, Context.BIND_AUTO_CREATE, this, mCarServiceConnection)) {
            Slogf.wtf(TAG, "cannot start car service");
        }
    }

    @Override
    public void sendUserLifecycleEvent(int eventType, UserHandle userFrom, UserHandle userTo) {
        mCarServiceProxy.sendUserLifecycleEvent(eventType,
                userFrom == null ? UserManagerHelper.USER_NULL : userFrom.getIdentifier(),
                userTo.getIdentifier());
        if (eventType == USER_LIFECYCLE_EVENT_TYPE_SWITCHING) {
            if (mExtraDisplayMonitor != null) {
                // TODO: b/341156326 - Consider how to handle OverlayDisplay for passengers.
                mExtraDisplayMonitor.handleCurrentUserSwitching(userTo.getIdentifier());
            }
            mCarDisplayCompatScaleProviderUpdatable.handleCurrentUserSwitching(userTo);
        }
    }

    @ExcludeFromCodeCoverageGeneratedReport(reason = DUMP_INFO)
    @Override
    public void dump(PrintWriter writer,  String[] args) {
        if (args != null && args.length > 0 && "--user-metrics-only".equals(args[0])) {
            mCarServiceProxy.dumpUserMetrics(new IndentingPrintWriter(writer));
            return;
        }

        if (args != null && args.length > 0 && "--dump-service-stacks".equals(args[0])) {
            File file = mCarServiceHelperInterface.dumpServiceStacks();
            if (file != null) {
                writer.printf("dumpServiceStacks ANR file path=%s\n", file.getAbsolutePath());
            } else {
                writer.printf("dumpServiceStacks no ANR file.\n");
            }
            return;
        }

        IndentingPrintWriter pw = new IndentingPrintWriter(writer);
        mCarServiceProxy.dump(pw);
        mCarLaunchParamsModifierUpdatable.dump(pw);
        mCarActivityInterceptorUpdatable.dump(pw);
        mCarDisplayCompatScaleProviderUpdatable.dump(pw);
    }

    @VisibleForTesting
    final class ICarServiceHelperImpl extends ICarServiceHelper.Stub {

        @Override
        public void setDisplayAllowlistForUser(int userId, int[] displayIds) {
            mCarLaunchParamsModifierUpdatable.setDisplayAllowListForUser(userId, displayIds);
        }

        @Override
        public void setPassengerDisplays(int[] displayIdsForPassenger) {
            mCarLaunchParamsModifierUpdatable.setPassengerDisplays(displayIdsForPassenger);
        }

        @Override
        public int setPersistentActivity(ComponentName activity, int displayId, int featureId) {
            return mCarLaunchParamsModifierUpdatable.setPersistentActivity(
                    activity, displayId, featureId);
        }

        @Override
        public void setPersistentActivitiesOnRootTask(@NonNull List<ComponentName> activities,
                IBinder rootTaskToken) {
            mCarLaunchParamsModifierUpdatable.setPersistentActivityOnRootTask(activities,
                    rootTaskToken);
        }

        @Override
        public void onRootTaskCreated(String name, ActivityManager.RunningTaskInfo taskInfo,
                IBinder token) {
            mTaskStackRepository.onRootTaskCreated(name, token);
        }

        @Override
        public void onRootTaskAppeared(String name, IBinder rootTaskToken) {
            mTaskStackRepository.onRootTaskAppeared(name, rootTaskToken);
        }

        @Override
        public void onRootTaskVanished(String name) {
            mTaskStackRepository.onRootTaskVanished(name);
        }

        @Override
        public void setLaunchBehaviorForRootTask(IBinder rootTaskToken, int behavior) {
            mCarLaunchParamsModifierUpdatable.setLaunchBehaviorForRootTask(rootTaskToken, behavior);
        }

        @Override
        public void setSafetyMode(boolean safe) {
            mCarServiceHelperInterface.setSafetyMode(safe);
        }

        @Override
        public UserHandle createUserEvenWhenDisallowed(String name, String userType, int flags) {
            return mCarServiceHelperInterface.createUserEvenWhenDisallowed(name, userType, flags);
        }

        @Override
        public void sendInitialUser(UserHandle user) {
            mCarServiceProxy.saveInitialUser(user);
        }

        @Override
        public void setProcessGroup(int pid, int group) {
            mCarServiceHelperInterface.setProcessGroup(pid, group);
        }

        @Override
        public int getProcessGroup(int pid) {
            return mCarServiceHelperInterface.getProcessGroup(pid);
        }

        @Override
        public int getMainDisplayAssignedToUser(int userId) {
            return mCarServiceHelperInterface.getMainDisplayAssignedToUser(userId);
        }

        @Override
        public int getUserAssignedToDisplay(int displayId) {
            return mCarServiceHelperInterface.getUserAssignedToDisplay(displayId);
        }

        @Override
        public boolean assignUserToExtraDisplay(int userId, int displayId) {
            return mCarServiceHelperInterface.assignUserToExtraDisplay(userId, displayId);
        }

        @Override
        public boolean unassignUserFromExtraDisplay(int userId, int displayId) {
            return mCarServiceHelperInterface.unassignUserFromExtraDisplay(userId, displayId);
        }

        @Override
        public boolean startUserInBackgroundVisibleOnDisplay(int userId, int displayId) {
            return mCarServiceHelperInterface.startUserInBackgroundVisibleOnDisplay(
                    userId, displayId);
        }

        @Override
        public void setProcessProfile(int pid, int uid, @NonNull String profile) {
            mCarServiceHelperInterface.setProcessProfile(pid, uid, profile);
        }

        @Override
        public int fetchAidlVhalPid() {
            return mCarServiceHelperInterface.fetchAidlVhalPid();
        }

        /**
         * @deprecated use
         * {@link com.android.internal.car.updatable.CarServiceHelperServiceUpdatableImpl.ICarServiceHelperImpl#requiresDisplayCompatForUser(String, int)}
         * instead.
         */
        @Deprecated
        @Override
        public boolean requiresDisplayCompat(String packageName) {
            return false;
        }

        @Override
        public boolean requiresDisplayCompatForUser(String packageName, int userId) {
            return mCarDisplayCompatScaleProviderUpdatable.requiresDisplayCompat(packageName,
                    userId);
        }

        @Override
        public float getDensityScaleFactor(@NonNull String packageName, @UserIdInt int userId,
                int displayId) {
            return mCarDisplayCompatScaleProviderUpdatable.getDensityScaleFactor(packageName,
                    userId, displayId);
        }

        @Override
        public void setDensityScaleFactor(@NonNull String packageName, @UserIdInt int userId,
                int displayId,
                float densityScaleFactor) {
            mCarDisplayCompatScaleProviderUpdatable.setDensityScaleFactor(packageName,
                    userId, displayId, densityScaleFactor);
        }
    }

    @VisibleForTesting
    void setCarDisplayCompatScaleProviderUpdatableImpl(
            CarDisplayCompatScaleProviderUpdatableImpl carDisplayCompatScaleProviderUpdatableImpl) {
        mCarDisplayCompatScaleProviderUpdatable = carDisplayCompatScaleProviderUpdatableImpl;
    }

    private final class CarServiceConnectedCallback extends ICarResultReceiver.Stub {
        @Override
        public void send(int resultCode, Bundle resultData) {
            mHandler.removeCallbacks(mCallbackForCarServiceUnresponsiveness);

            IBinder binder;
            if (resultData == null
                    || (binder = resultData.getBinder(ICAR_SYSTEM_SERVER_CLIENT)) == null) {
                Slogf.wtf(TAG, "setSystemServerConnections return NULL data or Binder.");
                handleCarServiceUnresponsive();
                return;
            }

            ICarSystemServerClient carService = ICarSystemServerClient.Stub.asInterface(binder);
            mCarServiceProxy.handleCarServiceConnection(carService);
        }
    }
}
