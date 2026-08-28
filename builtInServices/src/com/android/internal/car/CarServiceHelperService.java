/*
 * Copyright (C) 2017 The Android Open Source Project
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

import static android.view.Display.FLAG_PRIVATE;
import static android.view.Display.FLAG_TRUSTED;
import static android.view.Display.TYPE_OVERLAY;
import static android.view.Display.TYPE_VIRTUAL;

import static com.android.car.internal.common.CommonConstants.INVALID_PID;
import static com.android.car.internal.common.CommonConstants.USER_LIFECYCLE_EVENT_TYPE_CREATED;
import static com.android.car.internal.common.CommonConstants.USER_LIFECYCLE_EVENT_TYPE_INVISIBLE;
import static com.android.car.internal.common.CommonConstants.USER_LIFECYCLE_EVENT_TYPE_POST_UNLOCKED;
import static com.android.car.internal.common.CommonConstants.USER_LIFECYCLE_EVENT_TYPE_STARTING;
import static com.android.car.internal.common.CommonConstants.USER_LIFECYCLE_EVENT_TYPE_STOPPED;
import static com.android.car.internal.common.CommonConstants.USER_LIFECYCLE_EVENT_TYPE_STOPPING;
import static com.android.car.internal.common.CommonConstants.USER_LIFECYCLE_EVENT_TYPE_SWITCHING;
import static com.android.car.internal.common.CommonConstants.USER_LIFECYCLE_EVENT_TYPE_UNLOCKED;
import static com.android.car.internal.common.CommonConstants.USER_LIFECYCLE_EVENT_TYPE_UNLOCKING;
import static com.android.car.internal.common.CommonConstants.USER_LIFECYCLE_EVENT_TYPE_VISIBLE;
import static com.android.internal.util.FrameworkStatsLog.CAR_WATCHDOG_KILL_STATS_REPORTED;
import static com.android.internal.util.FrameworkStatsLog.CAR_WATCHDOG_KILL_STATS_REPORTED__KILL_REASON__KILLED_ON_ANR;
import static com.android.internal.util.FrameworkStatsLog.CAR_WATCHDOG_KILL_STATS_REPORTED__UID_STATE__UNKNOWN_UID_STATE;
import static com.android.internal.util.FrameworkStatsLog.CAR_WATCHDOG_KILL_STATS_REPORTED__SYSTEM_STATE__GARAGE_MODE;
import static com.android.internal.util.FrameworkStatsLog.CAR_WATCHDOG_KILL_STATS_REPORTED__SYSTEM_STATE__UNKNOWN_SYSTEM_STATE;
import static com.android.internal.util.function.pooled.PooledLambda.obtainMessage;
import static com.android.server.wm.ActivityInterceptorCallback.PRODUCT_ORDERED_ID;
import static com.android.window.flags.Flags.shellControlledLaunchParams;

import android.annotation.Hide;
import android.annotation.NonNull;
import android.annotation.Nullable;
import android.annotation.UserIdInt;
import android.app.ActivityManager;
import android.app.ActivityTaskManager;
import android.app.admin.DevicePolicyManager;
import android.app.admin.DevicePolicyManager.DevicePolicyOperation;
import android.app.admin.DevicePolicyManager.OperationSafetyReason;
import android.app.admin.DevicePolicySafetyChecker;
import android.automotive.watchdog.internal.ClientsNotRespondingInfo;
import android.automotive.watchdog.internal.GarageMode;
import android.automotive.watchdog.internal.ICarWatchdogMonitor;
import android.automotive.watchdog.internal.ProcessIdentifier;
import android.automotive.watchdog.internal.StateType;
import android.car.builtin.util.EventLogHelper;
import android.car.watchdoglib.CarWatchdogDaemonHelper;
import android.content.ComponentName;
import android.content.Context;
import android.content.pm.UserInfo;
import android.hardware.display.DisplayManager;
import android.hidl.manager.V1_0.IServiceManager;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import android.os.ServiceDebugInfo;
import android.os.ServiceManager;
import android.os.SystemClock;
import android.os.Trace;
import android.os.UserHandle;
import android.os.UserManager;
import android.system.Os;
import android.system.OsConstants;
import android.util.ArrayMap;
import android.util.Dumpable;
import android.util.Log;
import android.util.SparseArray;
import android.util.TimeUtils;
import android.view.Display;

import com.android.car.internal.common.UserHelperLite;
import com.android.car.internal.util.IndentingPrintWriter;
import com.android.internal.annotations.GuardedBy;
import com.android.internal.annotations.VisibleForTesting;
import com.android.internal.car.os.Util;
import com.android.internal.os.IResultReceiver;
import com.android.internal.util.CarWatchdogProcessStat;
import com.android.internal.util.CarWatchdogProcessStats;
import com.android.internal.util.FrameworkStatsLog;
import com.android.server.LocalServices;
import com.android.server.SystemService;
import com.android.server.Watchdog;
import com.android.server.am.StackTracesDumpHelper;
import com.android.server.pm.UserManagerInternal;
import com.android.server.pm.UserManagerInternal.UserLifecycleListener;
import com.android.server.pm.UserManagerInternal.UserVisibilityListener;
import com.android.server.utils.Slogf;
import com.android.server.utils.TimingsTraceAndSlog;
import com.android.server.wm.ActivityTaskManagerInternal;
import com.android.server.wm.ActivityTaskManagerService;
import com.android.server.wm.CarDisplayCompatScaleProvider;
import com.android.server.wm.CarLaunchParamsModifier;
import com.android.server.wm.CarLaunchRedirectActivityInterceptor;
import com.android.server.wm.CarLaunchRulesManager;
import com.android.server.wm.CarLaunchUtils;
import com.android.server.wm.CarServiceHelperTaskStackRepository;
import com.android.server.wm.CarUserDisplayTopology;
import com.android.server.wm.MediaTemplateActivityInterceptorForSuspension;
import com.android.server.wm.WindowManagerInternal;
import com.android.server.wm.WindowProcessController;
import com.android.server.wm.WindowProcessControllerHelper;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.lang.ref.WeakReference;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * System service side companion service for CarService. Starts car service and provide necessary
 * API for CarService. Only for car product.
 */
@Hide
public class CarServiceHelperService extends SystemService
        implements Dumpable, DevicePolicySafetyChecker, CarServiceHelperInterface {

    @VisibleForTesting
    static final String TAG = "CarServiceHelper";

    private static final boolean DBG = Log.isLoggable(TAG, Log.DEBUG);

    private static final String[] CAR_JAVA_STACKS_OF_INTEREST = new String[] {
            "com.android.car"
    };

    private static final String[] CAR_NATIVE_STACKS_OF_INTEREST = new String[] {
            "/system/bin/cardisplayproxyd",
            "/system/bin/carpowerpolicyd",
            "/system/bin/carwatchdogd",
            "/system/bin/evsmanagerd",
    };

    private static final List<String> CAR_HIDL_INTERFACES_OF_INTEREST = Arrays.asList(
            "android.hardware.automotive.audiocontrol@1.0::IAudioControl",
            "android.hardware.automotive.audiocontrol@2.0::IAudioControl",
            "android.hardware.automotive.can@1.0::ICanBus",
            "android.hardware.automotive.can@1.0::ICanController",
            "android.hardware.automotive.evs@1.0::IEvsEnumerator",
            "android.hardware.automotive.vehicle@2.0::IVehicle"
    );

    private static final String[] CAR_AIDL_INTERFACE_PREFIXES_OF_INTEREST = new String[] {
            "android.hardware.automotive.audiocontrol.IAudioControl/",
            "android.hardware.automotive.can.ICanController/",
            "android.hardware.automotive.evs.IEvsEnumerator/",
            "android.hardware.automotive.ivn.IIvnAndroidDevice/",
            "android.hardware.automotive.occupant_awareness.IOccupantAwareness/",
            "android.hardware.automotive.remoteaccess.IRemoteAccess/",
            "android.hardware.automotive.vehicle.IVehicle/",
    };

    // Message ID representing post-processing of process dumping.
    private static final int WHAT_POST_PROCESS_DUMPING = 1;
    // Message ID representing uploading metrics.
    private static final int WHAT_UPLOAD_METRICS = 2;

    private static final String CSHS_UPDATABLE_CLASSNAME_STRING =
            "com.android.internal.car.updatable.CarServiceHelperServiceUpdatableImpl";
    private static final String PROC_PID_STAT_PATTERN =
            "(?<pid>[0-9]*)\\s\\((?<name>\\S+)\\)\\s\\S\\s(?:-?[0-9]*\\s){18}"
                    + "(?<startClockTicks>[0-9]*)\\s(?:-?[0-9]*\\s)*-?[0-9]*";
    private static final String AIDL_VHAL_INTERFACE_PREFIX =
            "android.hardware.automotive.vehicle.IVehicle/";
    private static final String DEFAULT_PROC_ROOT_DIR = "/proc";

    private static final boolean sVisibleBackgroundUsersEnabled =
            UserManager.isVisibleBackgroundFullUsersEnabled();

    private static final Pattern sProcPidStatPattern = Pattern.compile(PROC_PID_STAT_PATTERN);

    static  {
        // Load this JNI before other classes are loaded.
        System.loadLibrary("carservicehelperjni");
    }

    private final Context mContext;
    private final Object mLock = new Object();
    @GuardedBy("mLock")
    private boolean mSystemBootCompleted;

    private final CarUserDisplayTopology mDisplayTopology;
    private final CarLaunchUtils mLaunchUtils;
    private final CarLaunchParamsModifier mCarLaunchParamsModifier;
    private final CarLaunchRulesManager mCarLaunchRulesManager;
    private final CarActivityInterceptor mCarActivityInterceptor;
    private final CarDisplayCompatScaleProvider mCarDisplayCompatScaleProvider;
    private final CarServiceHelperTaskStackRepository mTaskStackRepository;
    private final ActivityTaskManagerInternal mActivityTaskManagerInternal;
    private final DisplayManager mDisplayManager;

    private final Handler mHandler;
    private final HandlerThread mHandlerThread = new HandlerThread("CarServiceHelperService");

    private final ProcessTerminator mProcessTerminator = new ProcessTerminator();

    private final CarWatchdogDaemonHelper mCarWatchdogDaemonHelper;
    private final ICarWatchdogMonitorImpl mCarWatchdogMonitor = new ICarWatchdogMonitorImpl(this);
    private final CarWatchdogDaemonHelper.OnConnectionChangeListener mConnectionListener =
            (connected) -> {
                if (connected) {
                    registerMonitorToWatchdogDaemon();
                }
            };

    private final CarDevicePolicySafetyChecker mCarDevicePolicySafetyChecker;

    private CarServiceHelperServiceUpdatable mCarServiceHelperServiceUpdatable;

    private String mProcRootDir;

    /**
     * End-to-end time (from process start) for unlocking the first non-system user.
     */
    private long mFirstUnlockedUserDuration;

    public CarServiceHelperService(Context context) {
        this(context, new CarUserDisplayTopology(context), new CarLaunchUtils(context));
    }

    // TODO(b/387193964): Migrate to flexible constructor bodies and remove this constructor
    // once Java 25 becomes the default.
    private CarServiceHelperService(Context context, CarUserDisplayTopology displayTopology,
            CarLaunchUtils launchUtils) {
        this(context,
                displayTopology,
                launchUtils,
                new CarLaunchParamsModifier(displayTopology, launchUtils),
                shellControlledLaunchParams() ? new CarLaunchRulesManager(displayTopology) : null,
                new CarWatchdogDaemonHelper(TAG),
                /* carServiceHelperServiceUpdatable= */ null,
                /* carDevicePolicySafetyChecker= */ null,
                new CarActivityInterceptor(launchUtils),
                new CarDisplayCompatScaleProvider(context),
                DEFAULT_PROC_ROOT_DIR
        );
    }

    @VisibleForTesting
    CarServiceHelperService(
            Context context,
            CarUserDisplayTopology displayTopology,
            CarLaunchUtils launchUtils,
            CarLaunchParamsModifier carLaunchParamsModifier,
            @Nullable CarLaunchRulesManager carLaunchRulesManager,
            CarWatchdogDaemonHelper carWatchdogDaemonHelper,
            @Nullable CarServiceHelperServiceUpdatable carServiceHelperServiceUpdatable,
            @Nullable CarDevicePolicySafetyChecker carDevicePolicySafetyChecker,
            @Nullable CarActivityInterceptor carActivityInterceptor,
            @Nullable CarDisplayCompatScaleProvider carDisplayCompatScaleProvider,
            String procRootDir) {
        super(context);

        mContext = context;
        mDisplayTopology = displayTopology;
        mLaunchUtils = launchUtils;
        mHandlerThread.start();
        mHandler = new Handler(mHandlerThread.getLooper());
        mCarLaunchParamsModifier = carLaunchParamsModifier;
        mCarLaunchRulesManager = carLaunchRulesManager;
        mCarActivityInterceptor = carActivityInterceptor;
        mCarDisplayCompatScaleProvider = carDisplayCompatScaleProvider;
        mTaskStackRepository = new CarServiceHelperTaskStackRepository();
        mCarWatchdogDaemonHelper = carWatchdogDaemonHelper;
        mProcRootDir = procRootDir;
        try {
            if (carServiceHelperServiceUpdatable == null) {
                Map<String, Object> interfaces = new ArrayMap<>();
                interfaces.put(CarServiceHelperInterface.class.getSimpleName(), this);
                mCarServiceHelperServiceUpdatable = (CarServiceHelperServiceUpdatable) Class
                        .forName(CSHS_UPDATABLE_CLASSNAME_STRING)
                        .getConstructor(Context.class, Map.class)
                        .newInstance(mContext, interfaces);
                Slogf.d(TAG, "CarServiceHelperServiceUpdatable created via reflection.");
            } else {
                mCarServiceHelperServiceUpdatable = carServiceHelperServiceUpdatable;
            }
        } catch (Exception e) {
            // TODO(b/190458000): Define recovery mechanism.
            // can't create the CarServiceHelperServiceUpdatable object
            // crash the process
            Slogf.w(TAG, e, "*** CARHELPER KILLING SYSTEM PROCESS: "
                    + "Can't create CarServiceHelperServiceUpdatable.");
            Slogf.w(TAG, "*** GOODBYE!");
            Process.killProcess(Process.myPid());
            System.exit(10);
        }
        mCarLaunchParamsModifier.setDependencies(mCarDisplayCompatScaleProvider,
                mTaskStackRepository);

        mCarActivityInterceptor.init(mLaunchUtils);
        mCarActivityInterceptor.registerInterceptor(0,
                new MediaTemplateActivityInterceptorForSuspension());
        mCarActivityInterceptor.registerInterceptor(1, mCarDisplayCompatScaleProvider);
        mCarActivityInterceptor.registerInterceptor(2,
                new CarLaunchRedirectActivityInterceptor(context,
                        mTaskStackRepository));

        UserManagerInternal umi = LocalServices.getService(UserManagerInternal.class);
        if (umi != null) {
            umi.addUserLifecycleListener(new UserLifecycleListener() {
                @Override
                public void onUserCreated(UserInfo user, Object token) {
                    if (DBG) Slogf.d(TAG, "onUserCreated(): %s", user.toFullString());
                    mCarServiceHelperServiceUpdatable.sendUserLifecycleEvent(
                            USER_LIFECYCLE_EVENT_TYPE_CREATED, /* userFrom= */ null,
                            user.getUserHandle());
                }

                @Override
                public void onUserRemoved(UserInfo user) {
                    if (DBG) Slogf.d(TAG, "onUserRemoved(): %s", user.toFullString());
                    mCarServiceHelperServiceUpdatable.onUserRemoved(user.getUserHandle());
                }
            });
            umi.addUserVisibilityListener(new UserVisibilityListener() {
                @Override
                public void onUserVisibilityChanged(@UserIdInt int userId, boolean visible) {
                    if (DBG) {
                        Slogf.d(TAG, "onUserVisibilityChanged(%d, %b)", userId, visible);
                    }
                    int eventType = visible
                            ? USER_LIFECYCLE_EVENT_TYPE_VISIBLE
                            : USER_LIFECYCLE_EVENT_TYPE_INVISIBLE;
                    mCarServiceHelperServiceUpdatable.sendUserLifecycleEvent(eventType,
                            /* userFrom= */ null, UserHandle.of(userId));
                    mDisplayTopology.handleUserVisibilityChanged(userId, visible);
                }
            });
        } else {
            Slogf.e(TAG, "UserManagerInternal not available - should only happen on unit tests");
        }
        mCarDevicePolicySafetyChecker = carDevicePolicySafetyChecker == null
                ? new CarDevicePolicySafetyChecker(this)
                : carDevicePolicySafetyChecker;
        mActivityTaskManagerInternal = LocalServices.getService(ActivityTaskManagerInternal.class);
        mDisplayManager = mContext.getSystemService(DisplayManager.class);
    }

    @Override
    public void onBootPhase(int phase) {
        EventLogHelper.writeCarHelperBootPhase(phase);
        if (DBG) Slogf.d(TAG, "onBootPhase: %d", phase);

        TimingsTraceAndSlog t = newTimingsTraceAndSlog();
        if (phase == SystemService.PHASE_THIRD_PARTY_APPS_CAN_START) {
            t.traceBegin("onBootPhase.3pApps");
            // Initializing @{link CarDisplayCompatScaleProvider} here, because then it's possible
            // to cache the package states early before user starts interacting with apps.
            // Ideally this would happen after {@link SystemService#PHASE_ACTIVITY_MANAGER_READY}
            ActivityTaskManagerInternal activityTaskManagerInternal = getLocalService(
                    ActivityTaskManagerInternal.class);
            activityTaskManagerInternal.registerActivityStartInterceptor(
                    PRODUCT_ORDERED_ID,
                    mCarActivityInterceptor);
            mCarDisplayCompatScaleProvider.init();
            t.traceEnd();
        } else if (phase == SystemService.PHASE_BOOT_COMPLETED) {
            t.traceBegin("onBootPhase.completed");
            synchronized (mLock) {
                mSystemBootCompleted = true;
            }
            try {
                mCarWatchdogDaemonHelper.notifySystemStateChange(
                        StateType.BOOT_PHASE, phase, /* arg2= */ 0);
            } catch (RemoteException | RuntimeException e) {
                Slogf.w(TAG, "Failed to notify boot phase change: %s", e);
            }
            t.traceEnd();
        }
    }

    @Override
    public void onStart() {
        EventLogHelper.writeCarHelperStart();

        mCarWatchdogDaemonHelper.addOnConnectionChangeListener(mConnectionListener);
        mCarWatchdogDaemonHelper.connect();
        mCarServiceHelperServiceUpdatable.onStart();

        WindowManagerInternal wmInternal = LocalServices.getService(WindowManagerInternal.class);
        wmInternal.registerWindowFocusChangeListener(mWindowFocusChangeListener);

        // SystemUI can have early init because of unforeseen code-paths in core that can try to
        // call into launch params modifier via car service. So initialize car launch params
        // modifier as early as possible.
        // Since Car service helper service is started after PHASE_ACTIVITY_MANAGER_READY (meaning
        // that all system services are ready by then), it's safe to initialize
        // CarLaunchParamsModifier here.
        ActivityTaskManagerService atm =
                (ActivityTaskManagerService) ActivityTaskManager.getService();
        mLaunchUtils.init(atm);
        mDisplayTopology.init(atm);
        mCarLaunchParamsModifier.init(atm);
        if (shellControlledLaunchParams()) {
            mCarLaunchRulesManager.registerDefaultRules(atm);
        }
    }

    private final WindowManagerInternal.WindowFocusChangeListener mWindowFocusChangeListener =
            new WindowManagerInternal.WindowFocusChangeListener() {
                @Override
                public void focusChanged(IBinder focusedWindowToken) {
                    WindowProcessController topApp = mActivityTaskManagerInternal.getTopApp();
                    if (topApp == null) {
                        return;
                    }
                    int pid = topApp.getPid();
                    int uid = WindowProcessControllerHelper.getUid(topApp);
                    mCarServiceHelperServiceUpdatable.notifyFocusChanged(pid, uid);
                }
            };

    @Override
    public void dump(PrintWriter pw, String[] args) {
        // Usage: adb shell dumpsys system_server_dumper --name CarServiceHelper
        if (args == null || args.length == 0 || args[0].equals("-a")) {
            pw.printf("System boot completed: %b\n", mSystemBootCompleted);
            pw.print("First unlocked user duration: ");
            TimeUtils.formatDuration(mFirstUnlockedUserDuration, pw); pw.println();
            pw.printf("Queued tasks: %d\n", mProcessTerminator.mQueuedTask);
            mCarServiceHelperServiceUpdatable.dump(pw, args);
            mCarDisplayCompatScaleProvider.dump(
                    new IndentingPrintWriter(pw));
            mCarDevicePolicySafetyChecker.dump(pw);
            return;
        }

        if ("--is-operation-safe".equals(args[0]) & args.length > 1) {
            String arg1 = args[1];
            int operation = 0;
            try {
                operation = Integer.parseInt(arg1);
            } catch (Exception e) {
                pw.printf("Invalid operation type: %s\n", arg1);
                return;

            }
            int reason = getUnsafeOperationReason(operation);
            boolean safe = reason == DevicePolicyManager.OPERATION_SAFETY_REASON_NONE;
            pw.printf("Operation %s is %s. Reason: %s\n",
                    DevicePolicyManager.operationToString(operation),
                    safe ? "SAFE" : "UNSAFE",
                    DevicePolicyManager.operationSafetyReasonToString(reason));
            return;
        }

        if ("--user-metrics-only".equals(args[0]) || "--dump-service-stacks".equals(args[0])) {
            mCarServiceHelperServiceUpdatable.dump(pw, args);
            return;
        }

        pw.printf("Invalid args: %s\n", Arrays.toString(args));
    }

    @Override
    public String getDumpableName() {
        return "CarServiceHelper";
    }

    @Override
    public void onUserUnlocking(@NonNull TargetUser user) {
        EventLogHelper.writeCarHelperUserUnlocking(user.getUserIdentifier());
        if (DBG) Slogf.d(TAG, "onUserUnlocking(%s)", user);

        mCarServiceHelperServiceUpdatable
                .sendUserLifecycleEvent(USER_LIFECYCLE_EVENT_TYPE_UNLOCKING,
                        /* userFrom= */ null, user.getUserHandle());
    }

    @Override
    public void onUserUnlocked(@NonNull TargetUser user) {
        int userId = user.getUserIdentifier();
        EventLogHelper.writeCarHelperUserUnlocked(userId);
        if (DBG) Slogf.d(TAG, "onUserUnlocked(%s)", user);

        if (mFirstUnlockedUserDuration == 0 && !UserHelperLite.isHeadlessSystemUser(userId)) {
            mFirstUnlockedUserDuration = SystemClock.elapsedRealtime()
                    - Process.getStartElapsedRealtime();
            Slogf.i(TAG, "Time to unlock 1st user(%s): %s", user,
                    TimeUtils.formatDuration(mFirstUnlockedUserDuration));
        }
        mCarServiceHelperServiceUpdatable.sendUserLifecycleEvent(USER_LIFECYCLE_EVENT_TYPE_UNLOCKED,
                /* userFrom= */ null, user.getUserHandle());
    }

    @Override
    public void onUserStarting(@NonNull TargetUser user) {
        EventLogHelper.writeCarHelperUserStarting(user.getUserIdentifier());
        if (DBG) Slogf.d(TAG, "onUserStarting(%s)", user);

        mCarServiceHelperServiceUpdatable.sendUserLifecycleEvent(USER_LIFECYCLE_EVENT_TYPE_STARTING,
                /* userFrom= */ null, user.getUserHandle());
        int userId = user.getUserIdentifier();
        mDisplayTopology.handleUserStarting(userId);
    }

    @Override
    public void onUserStopping(@NonNull TargetUser user) {
        EventLogHelper.writeCarHelperUserStopping(user.getUserIdentifier());
        if (DBG) Slogf.d(TAG, "onUserStopping(%s)", user);

        mCarServiceHelperServiceUpdatable.sendUserLifecycleEvent(USER_LIFECYCLE_EVENT_TYPE_STOPPING,
                /* userFrom= */ null, user.getUserHandle());
        int userId = user.getUserIdentifier();
        mDisplayTopology.handleUserStopped(userId);
    }

    @Override
    public void onUserStopped(@NonNull TargetUser user) {
        EventLogHelper.writeCarHelperUserStopped(user.getUserIdentifier());
        if (DBG) Slogf.d(TAG, "onUserStopped(%s)", user);

        mCarServiceHelperServiceUpdatable.sendUserLifecycleEvent(USER_LIFECYCLE_EVENT_TYPE_STOPPED,
                /* userFrom= */ null, user.getUserHandle());
    }

    @Override
    public void onUserSwitching(@Nullable TargetUser from, @NonNull TargetUser to) {
        EventLogHelper.writeCarHelperUserSwitching(
                from == null ? UserHandle.USER_NULL : from.getUserIdentifier(),
                to.getUserIdentifier());
        if (DBG) Slogf.d(TAG, "onUserSwitching(%s>>%s)", from, to);

        mCarServiceHelperServiceUpdatable.sendUserLifecycleEvent(
                USER_LIFECYCLE_EVENT_TYPE_SWITCHING, from.getUserHandle(),
                to.getUserHandle());
        int userId = to.getUserIdentifier();
        mDisplayTopology.handleCurrentUserSwitching(userId);
        mCarDisplayCompatScaleProvider.handleCurrentUserSwitching(to.getUserHandle());
    }

    @Override
    public void onUserCompletedEvent(TargetUser user, UserCompletedEventType eventType) {
        UserHandle handle = user.getUserHandle();
        if (eventType.includesOnUserUnlocked()) {
            mCarServiceHelperServiceUpdatable.sendUserLifecycleEvent(
                    USER_LIFECYCLE_EVENT_TYPE_POST_UNLOCKED, /* userFrom= */ null, handle);
        }
    }

    @Override // from DevicePolicySafetyChecker
    @OperationSafetyReason
    public int getUnsafeOperationReason(@DevicePolicyOperation int operation) {
        return mCarDevicePolicySafetyChecker.isDevicePolicyOperationSafe(operation)
                ? DevicePolicyManager.OPERATION_SAFETY_REASON_NONE
                : DevicePolicyManager.OPERATION_SAFETY_REASON_DRIVING_DISTRACTION;
    }

    @Override // from DevicePolicySafetyChecker
    public boolean isSafeOperation(@OperationSafetyReason int reason) {
        return mCarDevicePolicySafetyChecker.isSafe();
    }

    @Override // from DevicePolicySafetyChecker
    public void onFactoryReset(IResultReceiver callback) {
        if (DBG) Slogf.d(TAG, "onFactoryReset: %s", callback);
        if (callback != null) {
            mCarServiceHelperServiceUpdatable.onFactoryReset((resultCode, resultData) -> {
                try {
                    callback.send(resultCode, resultData);
                } catch (RemoteException e) {
                    Slogf.w(TAG, e,
                            "Callback to DevicePolicySafetyChecker threw RemoteException");
                }
            });
        }
    }

    @Override
    public boolean isUserSupported(TargetUser user) {
        boolean isPreCreated = user.isPreCreated();
        if (isPreCreated && DBG) {
            Slogf.d(TAG, "Not supporting Pre-created user %s", user);
        }
        return !isPreCreated;
    }

    private TimingsTraceAndSlog newTimingsTraceAndSlog() {
        return new TimingsTraceAndSlog(TAG, Trace.TRACE_TAG_SYSTEM_SERVER);
    }

    // Adapted from frameworks/base/services/core/java/com/android/server/Watchdog.java
    // TODO(b/131861630) use implementation common with Watchdog.java
    private static void addInterestingHidlPids(HashSet<Integer> pids) {
        try {
            IServiceManager serviceManager = IServiceManager.getService();
            List<IServiceManager.InstanceDebugInfo> dump = serviceManager.debugDump();
            for (IServiceManager.InstanceDebugInfo info : dump) {
                if (info.pid == IServiceManager.PidConstant.NO_PID) {
                    continue;
                }

                if (Watchdog.HAL_INTERFACES_OF_INTEREST.contains(info.interfaceName)
                        || CAR_HIDL_INTERFACES_OF_INTEREST.contains(info.interfaceName)) {
                    pids.add(info.pid);
                }
            }
        } catch (RemoteException e) {
            Slogf.w(TAG, "Remote exception while querying HIDL service manager", e);
        }
    }

    // Adapted from frameworks/base/services/core/java/com/android/server/Watchdog.java
    // TODO(b/131861630) use implementation common with Watchdog.java
    private static void addInterestingAidlPids(HashSet<Integer> pids) {
        ServiceDebugInfo[] infos = ServiceManager.getServiceDebugInfo();
        if (infos == null) return;

        for (ServiceDebugInfo info : infos) {
            if (matchesInterestingAidlInterfacePrefixes(
                    Watchdog.AIDL_INTERFACE_PREFIXES_OF_INTEREST, info.name)
                    || matchesInterestingAidlInterfacePrefixes(
                    CAR_AIDL_INTERFACE_PREFIXES_OF_INTEREST, info.name)) {
                pids.add(info.debugPid);
            }
        }
    }

    private static boolean matchesInterestingAidlInterfacePrefixes(String[] interfacePrefixes,
            String interfaceName) {
        for (String prefix : interfacePrefixes) {
            if (interfaceName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    // Adapted from frameworks/base/services/core/java/com/android/server/Watchdog.java
    // TODO(b/131861630) use implementation common with Watchdog.java
    private static ArrayList<Integer> getInterestingNativePids() {
        HashSet<Integer> pids = new HashSet<Integer>();
        addInterestingHidlPids(pids);
        addInterestingAidlPids(pids);

        String[] nativeStacksOfInterest = Arrays.copyOf(Watchdog.NATIVE_STACKS_OF_INTEREST,
                Watchdog.NATIVE_STACKS_OF_INTEREST.length + CAR_NATIVE_STACKS_OF_INTEREST.length);
        System.arraycopy(CAR_NATIVE_STACKS_OF_INTEREST, 0, nativeStacksOfInterest,
                Watchdog.NATIVE_STACKS_OF_INTEREST.length, CAR_NATIVE_STACKS_OF_INTEREST.length);
        int[] nativePids = Process.getPidsForCommands(nativeStacksOfInterest);
        if (nativePids != null) {
            for (int i : nativePids) {
                pids.add(i);
            }
        }

        return new ArrayList<Integer>(pids);
    }

    private static List<Integer> getInterestingJavaPids() {
        HashSet<Integer> pids = new HashSet<Integer>();

        int[] javaPids = Process.getPidsForCommands(CAR_JAVA_STACKS_OF_INTEREST);
        if (javaPids != null) {
            for (int pid : javaPids) {
                pids.add(pid);
            }
        }

        return new ArrayList<Integer>(pids);
    }

    static CarWatchdogProcessStats constructCarWatchdogProcessStatsLocked(
            List<ProcessIdentifier> clients) {
        CarWatchdogProcessStats.Builder carWatchdogProcessStats =
                CarWatchdogProcessStats.newBuilder();
        for (int i = 0; i < clients.size(); i++) {
            ProcessIdentifier client = clients.get(i);
            CarWatchdogProcessStat.Builder carWatchdogProcessStat =
                    CarWatchdogProcessStat.newBuilder()
                        .setProcessName(client.processName)
                        .setUptimeMillis(client.startTimeMillis);
            carWatchdogProcessStats.addProcessStat(carWatchdogProcessStat.build());
        }
        return carWatchdogProcessStats.build();
    }

    /**
     * Dumps service stack
     */
    // Borrowed from Watchdog.java.  Create an ANR file from the call stacks.
    @Override
    @Nullable
    public File dumpServiceStacks() {
        ArrayList<Integer> pids = new ArrayList<>();
        pids.add(Process.myPid());
        pids.addAll(getInterestingJavaPids());

        // Use the long version used by Watchdog since the short version is removed by the compiler.
        return StackTracesDumpHelper.dumpStackTraces(
                pids, /* processCpuTracker= */ null, /* lastPids= */ null,
                CompletableFuture.completedFuture(getInterestingNativePids()),
                /* logExceptionCreatingFile= */ null, /* subject= */ null,
                /* criticalEventSection= */ null, /* extraHeaders= */ null,
                 Runnable::run, /* latencyTracker= */ null);
    }

    @Override
    public void setProcessGroup(int pid, int group) {
        Process.setProcessGroup(pid, group);
    }

    @Override
    public int getProcessGroup(int pid) {
        return Process.getProcessGroup(pid);
    }

    @Override
    public boolean startUserInBackgroundVisibleOnDisplay(int userId, int displayId) {
        ActivityManager am = mContext.getSystemService(ActivityManager.class);
        return am.startUserInBackgroundVisibleOnDisplay(userId, displayId);
    }

    @Override
    public void setProcessProfile(int pid, int uid, @NonNull String profile) {
        Util.setProcessProfile(pid, uid, profile);
    }

    @Override
    public int fetchAidlVhalPid() {
        ServiceDebugInfo[] infos = ServiceManager.getServiceDebugInfo();
        if (infos == null) {
            Slogf.w(TAG, "Service debug info returned by the service manager is null");
            return INVALID_PID;
        }

        for (ServiceDebugInfo info : infos) {
            if (info.name.startsWith(AIDL_VHAL_INTERFACE_PREFIX)) {
                return info.debugPid;
            }
        }
        Slogf.w(TAG, "Service manager doesn't have the AIDL VHAL service instance for interface"
                + " prefix %s", AIDL_VHAL_INTERFACE_PREFIX);
        return INVALID_PID;
    }

    @Override
    public void onRootTaskCreated(String name, IBinder rootTaskToken) {
        mTaskStackRepository.onRootTaskCreated(name, rootTaskToken);
    }

    @Override
    public void onRootTaskAppeared(String name, IBinder rootTaskToken) {
        mTaskStackRepository.onRootTaskAppeared(name, rootTaskToken);
    }

    @Override
    public void onRootTaskVanished(String name) {
        mTaskStackRepository.onRootTaskVanished(name);
    }

    @Nullable
    @Override
    public android.content.res.CompatScaleWrapper getCompatScaleForUser(
            @NonNull String packageName, @UserIdInt int userId) {
        return mCarDisplayCompatScaleProvider.getCompatScaleForUser(packageName, userId);
    }

    @Override
    public boolean requiresDisplayCompat(@NonNull String packageName, @UserIdInt int userId) {
        return mCarDisplayCompatScaleProvider.requiresDisplayCompat(packageName, userId);
    }

    @Override
    public float getDensityScaleFactor(
            @NonNull String packageName, @UserIdInt int userId, int displayId) {
        return mCarDisplayCompatScaleProvider.getDensityScaleFactor(packageName, userId, displayId);
    }

    @Override
    public void setDensityScaleFactor(@NonNull String packageName, @UserIdInt int userId,
            int displayId, float densityScaleFactor) {
        mCarDisplayCompatScaleProvider.setDensityScaleFactor(
                packageName, userId, displayId, densityScaleFactor);
    }

    @Override
    public void setDisplayAllowlistForUser(int userId, int[] displayIds) {
        mDisplayTopology.setDisplayAllowListForUser(userId, displayIds);
    }

    @Override
    public void setPassengerDisplays(int[] displayIdsForPassenger) {
        mDisplayTopology.setPassengerDisplays(displayIdsForPassenger);
    }

    @Override
    public int setPersistentActivity(ComponentName activity, int displayId,
            int featureId) {
        return mCarLaunchParamsModifier.setPersistentActivity(activity, displayId, featureId);
    }

    @Override
    public void setPersistentActivitiesOnRootTask(
            @NonNull List<ComponentName> activities,
            IBinder rootTaskToken, @UserIdInt int userId) {
        mCarLaunchParamsModifier.setPersistentActivityOnRootTask(activities, rootTaskToken, userId);
    }

    @Override
    public void setLaunchBehaviorForRootTask(IBinder rootTaskToken, int behavior) {
        mCarLaunchParamsModifier.setLaunchBehaviorForRootTask(rootTaskToken, behavior);
    }

    @VisibleForTesting
    void handleClientsNotResponding(@NonNull List<ProcessIdentifier> processIdentifiers) {
        mProcessTerminator.requestTerminateProcesses(processIdentifiers);
    }

    @VisibleForTesting
    void handleClientsNotResponding(@NonNull ClientsNotRespondingInfo clientsNotRespondingInfo) {
        mProcessTerminator.requestTerminateProcesses(clientsNotRespondingInfo);
    }

    private void registerMonitorToWatchdogDaemon() {
        try {
            mCarWatchdogDaemonHelper.registerMonitor(mCarWatchdogMonitor);
            synchronized (mLock) {
                if (!mSystemBootCompleted) {
                    return;
                }
            }
            mCarWatchdogDaemonHelper.notifySystemStateChange(
                    StateType.BOOT_PHASE, SystemService.PHASE_BOOT_COMPLETED, /* arg2= */ 0);
        } catch (RemoteException | RuntimeException e) {
            Slogf.w(TAG, "Cannot register to car watchdog daemon: %s", e);
        }
    }

    private void killProcesses(List<ProcessIdentifier> processIdentifiers,
            boolean useSigsys) {
        for (int i = 0; i < processIdentifiers.size(); i++) {
            ProcessIdentifier processIdentifier = processIdentifiers.get(i);
            ProcessInfo processInfo = getProcessInfo(processIdentifier.pid);
            // TODO(b/392937279): add a CTS test to verify that the processes are killed
            if (useSigsys) {
                Process.sendSignal(processIdentifier.pid, OsConstants.SIGSYS);
            } else {
                Process.killProcess(processIdentifier.pid);
            }
            Slogf.w(TAG, "carwatchdog killed %s %s", getProcessCmdLine(processIdentifier.pid),
                    processInfo);
        }
    }

    private void reportProcessesToMonitor(List<ProcessIdentifier> processIdentifiers) {
        if (processIdentifiers.isEmpty()) {
            return;
        }
        try {
            mCarWatchdogDaemonHelper.tellDumpFinished(mCarWatchdogMonitor, processIdentifiers);
        } catch (RemoteException | RuntimeException e) {
            StringBuilder builder = new StringBuilder("[");
            for (int i = 1; i < processIdentifiers.size(); i++) {
                builder.append(processIdentifiers.get(i)).append(", ");
            }
            if (builder.length() > 1) {
                builder.delete(builder.length() - 2, builder.length());
            }
            builder.append(']');
            Slogf.e(TAG, "Cannot report monitor result to car "
                    + "watchdog daemon for PIDs = %s: %s", builder.toString(), e);
        }
    }

    private String getProcessCmdLine(int pid) {
        String filename = String.format(Locale.getDefault(), "%s/%d/cmdline", mProcRootDir, pid);
        try (BufferedReader reader = new BufferedReader(new FileReader(filename))) {
            String line = reader.readLine().replace('\0', ' ').trim();
            int index = line.indexOf(' ');
            if (index != -1) {
                line = line.substring(0, index);
            }
            return Paths.get(line).getFileName().toString();
        } catch (IOException | RuntimeException e) {
            Slogf.w(TAG, "Cannot read %s", filename);
            return ProcessInfo.UNKNOWN_PROCESS;
        }
    }

    private ProcessInfo getProcessInfo(int pid) {
        String filename = String.format(Locale.getDefault(), "%s/%d/stat", mProcRootDir, pid);
        try (BufferedReader reader = new BufferedReader(new FileReader(filename))) {
            String line = reader.readLine().replace('\0', ' ').trim();
            Matcher m = sProcPidStatPattern.matcher(line);
            if (m.find()) {
                int readPid = Integer.parseInt(Objects.requireNonNull(m.group("pid")));
                if (readPid == pid) {
                    return new ProcessInfo(pid, m.group("name"),
                            Long.parseLong(Objects.requireNonNull(m.group("startClockTicks"))));
                }
            }
        } catch (IOException | RuntimeException e) {
            Slogf.w(TAG, e, "Cannot read %s", filename);
        }
        return new ProcessInfo(pid, ProcessInfo.UNKNOWN_PROCESS, ProcessInfo.INVALID_START_TIME);
    }

    @Override
    public void setSafetyMode(boolean safe) {
        mCarDevicePolicySafetyChecker.setSafe(safe);
    }

    @Override
    public UserHandle createUserEvenWhenDisallowed(String name, String userType, int flags) {
        if (DBG) {
            Slogf.d(TAG, "createUserEvenWhenDisallowed(): name=%s, type=%s, flags=%s",
                    UserHelperLite.safeName(name), userType, UserInfo.flagsToString(flags));
        }
        UserManagerInternal umi = LocalServices.getService(UserManagerInternal.class);
        try {
            UserInfo user = umi.createUserEvenWhenDisallowed(name, userType, flags,
                    /* disallowedPackages= */ null, /* token= */ null);
            if (DBG) {
                Slogf.d(TAG, "User created: %s", (user == null ? "null" : user.toFullString()));
            }
            // TODO(b/172691310): decide if user should be affiliated when DeviceOwner is set
            return user.getUserHandle();
        } catch (UserManager.CheckedUserOperationException e) {
            Slogf.e(TAG, e, "Error creating user");
            return null;
        }
    }

    @Override
    public int getMainDisplayAssignedToUser(int userId) {
        UserManagerInternal umi = LocalServices.getService(UserManagerInternal.class);
        int displayId = umi.getMainDisplayAssignedToUser(userId);
        if (DBG) {
            Slogf.d(TAG, "getMainDisplayAssignedToUser(%d): %d", userId, displayId);
        }
        return displayId;
    }

    @Override
    public int getUserAssignedToDisplay(int displayId) {
        UserManagerInternal umi = LocalServices.getService(UserManagerInternal.class);
        int userId = umi.getUserAssignedToDisplay(displayId);
        if (DBG) {
            Slogf.d(TAG, "getUserAssignedToDisplay(%d): %d", displayId, userId);
        }
        return userId;
    }

    @Override
    public boolean assignUserToExtraDisplay(int userId, int displayId) {
        UserManagerInternal umi = LocalServices.getService(UserManagerInternal.class);
        boolean success = umi.assignUserToExtraDisplay(userId, displayId);
        if (DBG) {
            Slogf.d(TAG, "assignUserToExtraDisplay(userId=%d, displayId=%d): %b",
                    userId, displayId, success);
        }
        return success;
    }

    @Override
    public boolean unassignUserFromExtraDisplay(int userId, int displayId) {
        UserManagerInternal umi = LocalServices.getService(UserManagerInternal.class);
        boolean success = umi.unassignUserFromExtraDisplay(userId, displayId);
        if (DBG) {
            Slogf.d(TAG, "unassignUserFromExtraDisplay(userId=%d, displayId=%d): %b",
                    userId, displayId, success);
        }
        return success;
    }

    @Override
    public boolean isVisibleBackgroundUsersEnabled() {
        return sVisibleBackgroundUsersEnabled;
    }

    @Override
    public boolean isPublicOverlayDisplay(int displayId) {
        Display display = mDisplayManager.getDisplay(displayId);
        if (display == null) {
            return false;
        }
        int displayFlags = display.getFlags();
        return ((displayFlags & FLAG_PRIVATE) == 0 && (displayFlags & FLAG_TRUSTED) != 0
                && display.getType() == TYPE_OVERLAY);
    }

    @Override
    public boolean isPublicVirtualDisplay(int displayId) {
        Display display = mDisplayManager.getDisplay(displayId);
        if (display == null) {
            return false;
        }
        int displayFlags = display.getFlags();
        return ((displayFlags & FLAG_PRIVATE) == 0 && display.getType() == TYPE_VIRTUAL);
    }

    @Override
    public @UserIdInt int getOwnerUserIdForDisplay(int displayId) {
        Display display = mDisplayManager.getDisplay(displayId);
        if (display == null) {
            return UserHandle.USER_NULL;
        }
        return UserHandle.getUserId(display.getOwnerUid());
    }

    private class ICarWatchdogMonitorImpl extends ICarWatchdogMonitor.Stub {
        private final WeakReference<CarServiceHelperService> mService;

        private ICarWatchdogMonitorImpl(CarServiceHelperService service) {
            mService = new WeakReference<>(service);
        }

        @Override
        public void onClientsNotResponding(List<ProcessIdentifier> processIdentifiers) {
            CarServiceHelperService service = mService.get();
            if (service == null || processIdentifiers == null || processIdentifiers.isEmpty()) {
                return;
            }
            service.handleClientsNotResponding(processIdentifiers);
        }
        @Override
        public void onClientsNotRespondingWithSystemState(
                    ClientsNotRespondingInfo clientsNotRespondingInfo) {
            CarServiceHelperService service = mService.get();
            if (service == null || clientsNotRespondingInfo == null
                    || clientsNotRespondingInfo.processIdentifiers == null
                    || clientsNotRespondingInfo.processIdentifiers.isEmpty()) {
                return;
            }
            service.handleClientsNotResponding(clientsNotRespondingInfo);
        }
    }

    private final class ProcessTerminator {

        private static final long ONE_SECOND_MS = 1_000L;

        private static final long SIGSYS_DELAY_MS = 500;

        private final Object mProcessLock = new Object();
        private ExecutorService mExecutor;
        @GuardedBy("mProcessLock")
        private int mQueuedTask;

        public void requestTerminateProcesses(@NonNull List<ProcessIdentifier> processIdentifiers) {
            if (processIdentifiers.isEmpty()) {
                return;
            }
            long startTimeMs = SystemClock.uptimeMillis();
            synchronized (mProcessLock) {
                // If there is a running thread, we re-use it instead of starting a new thread.
                if (mExecutor == null) {
                    mExecutor = Executors.newSingleThreadExecutor();
                }
                mQueuedTask++;
            }
            mExecutor.execute(() -> {
                TimingsTraceAndSlog t = newTimingsTraceAndSlog();
                t.traceBegin("DumpAndKillProcesses_ProcessIdentifiers");
                EventLogHelper.writeCarHelperWatchdogAnrKill();
                removeDeadProcesses(/* out */ processIdentifiers);
                if (processIdentifiers.isEmpty()) {
                    t.traceEnd();
                    return;
                }

                dumpProcesses(processIdentifiers);

                long killWaitMs = SystemClock.uptimeMillis() - startTimeMs;
                // To give clients a chance of wrapping up before the termination.
                mHandler.postDelayed(() -> {
                    removeDeadProcesses(/* out */ processIdentifiers);
                    if (processIdentifiers.isEmpty()) {
                        return;
                    }
                    killProcesses(processIdentifiers, /* useSigsys= */ false);
                    reportProcessesToMonitor(processIdentifiers);
                }, (killWaitMs < ONE_SECOND_MS ? ONE_SECOND_MS - killWaitMs : 0));

                // mExecutor will be stopped from the main thread, if there is no queued task.
                mHandler.sendMessage(obtainMessage(ProcessTerminator::postProcessing, this)
                        .setWhat(WHAT_POST_PROCESS_DUMPING));
                t.traceEnd();
            });
        }

        public void requestTerminateProcesses(
                @NonNull ClientsNotRespondingInfo clientsNotRespondingInfo) {
            if (clientsNotRespondingInfo.processIdentifiers.isEmpty()) {
                return;
            }
            long startTimeMs = SystemClock.uptimeMillis();
            synchronized (mProcessLock) {
                // If there is a running thread, we re-use it instead of starting a new thread.
                if (mExecutor == null) {
                    mExecutor = Executors.newSingleThreadExecutor();
                }
                mQueuedTask++;
            }
            mExecutor.execute(() -> {
                TimingsTraceAndSlog t = newTimingsTraceAndSlog();
                t.traceBegin("DumpAndKillProcesses");
                EventLogHelper.writeCarHelperWatchdogAnrKill();
                List<ProcessIdentifier> processIdentifiers =
                        clientsNotRespondingInfo.processIdentifiers;
                removeDeadProcesses(/* out */ processIdentifiers);
                if (processIdentifiers.isEmpty()) {
                    t.traceEnd();
                    return;
                }

                dumpProcesses(processIdentifiers);

                Runnable killProcessRunnable = new Runnable() {
                    public void run() {
                        removeDeadProcesses(/* out */ processIdentifiers);
                        if (processIdentifiers.isEmpty()) {
                            return;
                        }
                        killProcesses(processIdentifiers, /* useSigsys= */ true);
                        mHandler.postDelayed(() -> {
                            List<ProcessIdentifier> processIdentifiersNotKilled =
                                    new ArrayList<>();

                            for (int i = 0; i < processIdentifiers.size(); i++) {
                                ProcessIdentifier processIdentifier = processIdentifiers.get(i);
                                int pid = processIdentifier.pid;
                                ProcessInfo processInfo = getProcessInfo(pid);
                                if (processInfo.doMatch(pid, processIdentifier.startTimeMillis)) {
                                    processIdentifiersNotKilled.add(processIdentifier);
                                }
                            }

                            killProcesses(processIdentifiersNotKilled, /* useSigsys= */ false);
                            reportProcessesToMonitor(processIdentifiers);

                            mHandler.sendMessage(
                                    obtainMessage(
                                        ProcessTerminator::pushClientsNotRespondingKillMetrics,
                                        processIdentifiers, clientsNotRespondingInfo.garageMode)
                                        .setWhat(WHAT_UPLOAD_METRICS));
                        }, SIGSYS_DELAY_MS);
                    }
                };

                long killWaitMs = SystemClock.uptimeMillis() - startTimeMs;
                // To give clients a chance of wrapping up before the termination.
                mHandler.postDelayed(killProcessRunnable,
                        (killWaitMs < ONE_SECOND_MS ? ONE_SECOND_MS - killWaitMs : 0));

                // mExecutor will be stopped from the main thread, if there is no queued task.
                mHandler.sendMessage(obtainMessage(ProcessTerminator::postProcessing, this)
                        .setWhat(WHAT_POST_PROCESS_DUMPING));
                t.traceEnd();
            });
        }

        private void postProcessing() {
            synchronized (mProcessLock) {
                mQueuedTask--;
                if (mQueuedTask == 0) {
                    mExecutor.shutdown();
                    mExecutor = null;
                }
            }
        }

        private void dumpProcesses(List<ProcessIdentifier> processIdentifiers) {
            ArrayList<Integer> javaPids = new ArrayList<>(1);
            ArrayList<Integer> nativePids = new ArrayList<>();
            for (int i = 0; i < processIdentifiers.size(); i++) {
                ProcessIdentifier processIdentifier = processIdentifiers.get(i);
                if (DBG) {
                    Slogf.d(TAG, "Dumping and killing process(pid: %d)", processIdentifier.pid);
                }
                try {
                    if (isJavaApp(processIdentifier.pid)) {
                        javaPids.add(processIdentifier.pid);
                    } else {
                        nativePids.add(processIdentifier.pid);
                    }
                } catch (IOException e) {
                    Slogf.w(TAG, "Cannot get process information for pid %d: %s",
                            processIdentifier.pid, e);
                }
            }
            javaPids.addAll(getInterestingJavaPids());
            nativePids.addAll(getInterestingNativePids());
            StackTracesDumpHelper.dumpStackTraces(
                    /* firstPids= */ javaPids, /* processCpuTracker= */ null, /* lastPids= */ null,
                    /* nativePids= */ CompletableFuture.completedFuture(nativePids),
                    /* logExceptionCreatingFile= */ null,
                    /* auxiliaryTaskExecutor= */ Runnable::run, /* latencyTracker= */ null);
        }

        private boolean isJavaApp(int pid) throws IOException {
            Path exePath = new File(String.format(Locale.getDefault(),
                    "%s/%d/exe", mProcRootDir, pid)).toPath();
            String target = Files.readSymbolicLink(exePath).toString();
            // Zygote's target exe is also /system/bin/app_process32 or /system/bin/app_process64.
            // But, we can be very sure that Zygote will not be the client of car watchdog daemon.
            return target.equals("/system/bin/app_process32")
                || target.equals("/system/bin/app_process64");
        }

        private static void pushClientsNotRespondingKillMetrics(
                List<ProcessIdentifier> processIdentifiers, int garageMode) {
            SparseArray<List<ProcessIdentifier>> clientsByUid = new SparseArray<>();
            for (int i = 0; i < processIdentifiers.size(); i++) {
                ProcessIdentifier processIdentifier = processIdentifiers.get(i);
                if (!clientsByUid.contains(processIdentifier.uid)) {
                    clientsByUid.put(processIdentifier.uid, new ArrayList());
                }
                clientsByUid.get(processIdentifier.uid).add(processIdentifier);
            }

            for (int i = 0; i < clientsByUid.size(); i++) {
                List<ProcessIdentifier> clients = clientsByUid.valueAt(i);
                FrameworkStatsLog.write(CAR_WATCHDOG_KILL_STATS_REPORTED,
                        clientsByUid.keyAt(i),
                        CAR_WATCHDOG_KILL_STATS_REPORTED__UID_STATE__UNKNOWN_UID_STATE,
                        garageMode == GarageMode.GARAGE_MODE_ON
                            ? CAR_WATCHDOG_KILL_STATS_REPORTED__SYSTEM_STATE__GARAGE_MODE
                            : CAR_WATCHDOG_KILL_STATS_REPORTED__SYSTEM_STATE__UNKNOWN_SYSTEM_STATE,
                        CAR_WATCHDOG_KILL_STATS_REPORTED__KILL_REASON__KILLED_ON_ANR,
                        constructCarWatchdogProcessStatsLocked(clients).toByteArray(),
                       /* arg6= */ null);
            }
        }

        private List<ProcessIdentifier> removeDeadProcesses(
                List<ProcessIdentifier> processIdentifiers) {
            processIdentifiers.removeIf(processIdentifier -> {
                ProcessInfo processInfo = getProcessInfo(processIdentifier.pid);
                return !processInfo.doMatch(processIdentifier.pid,
                    processIdentifier.startTimeMillis);
            });
            return processIdentifiers;
        }
    }

    private static final class ProcessInfo {
        public static final String UNKNOWN_PROCESS = "unknown process";
        public static final int INVALID_START_TIME = -1;

        private static final long MILLIS_PER_JIFFY = 1000L / Os.sysconf(OsConstants._SC_CLK_TCK);

        public final int pid;
        public final String name;
        public final long startTimeMillis;

        ProcessInfo(int pid, String name, long startClockTicks) {
            this.pid = pid;
            this.name = name;
            this.startTimeMillis = startClockTicks != INVALID_START_TIME
                    ? startClockTicks * MILLIS_PER_JIFFY : INVALID_START_TIME;
        }

        boolean doMatch(int pid, long startTimeMillis) {
            // Start time reported by the services that monitor the process health will be either
            // the actual start time of the pid or the elapsed real time when the pid was last seen
            // alive. Thus, verify whether the given start time is at least the actual start time of
            // the pid.
            return this.pid == pid && (this.startTimeMillis == INVALID_START_TIME
                    || this.startTimeMillis <= startTimeMillis);
        }

        @Override
        public String toString() {
            return new StringBuilder("ProcessInfo { pid = ").append(pid)
                    .append(", name = ").append(name)
                    .append(", startTimeMillis = ")
                    .append(startTimeMillis != INVALID_START_TIME ? startTimeMillis : "invalid")
                    .append(" }").toString();
        }
    }
}
