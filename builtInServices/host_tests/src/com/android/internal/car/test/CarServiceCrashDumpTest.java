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

package com.android.internal.car.test;

import static com.google.common.truth.Truth.assertWithMessage;

import com.android.compatibility.common.util.CommonTestUtils;
import com.android.tradefed.log.LogUtil.CLog;
import com.android.tradefed.testtype.DeviceJUnit4ClassRunner;
import com.android.tradefed.testtype.junit4.BaseHostJUnit4Test;
import com.android.tradefed.util.RunUtil;

import static org.junit.Assume.assumeTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

@RunWith(DeviceJUnit4ClassRunner.class)
public final class CarServiceCrashDumpTest extends BaseHostJUnit4Test {
    private static final int DEFAULT_TIMEOUT_SEC = 60;
    private static final long LOG_READOUT_DELAY_MS = 40000;
    private static final String BUILD_TYPE_PROPERTY = "ro.build.type";

    // This must be in sync with Watchdog.HAL_INTERFACES_OF_INTEREST.
    private static final List<String> HAL_INTERFACES_OF_INTEREST = Arrays.asList(
            "android.hardware.audio@4.0::IDevicesFactory",
            "android.hardware.audio@5.0::IDevicesFactory",
            "android.hardware.audio@6.0::IDevicesFactory",
            "android.hardware.audio@7.0::IDevicesFactory",
            "android.hardware.biometrics.face@1.0::IBiometricsFace",
            "android.hardware.biometrics.fingerprint@2.1::IBiometricsFingerprint",
            "android.hardware.bluetooth@1.0::IBluetoothHci",
            "android.hardware.camera.provider@2.4::ICameraProvider",
            "android.hardware.gnss@1.0::IGnss",
            "android.hardware.graphics.allocator@2.0::IAllocator",
            "android.hardware.graphics.allocator@4.0::IAllocator",
            "android.hardware.graphics.composer@2.1::IComposer",
            "android.hardware.health@2.0::IHealth",
            "android.hardware.light@2.0::ILight",
            "android.hardware.media.c2@1.0::IComponentStore",
            "android.hardware.media.omx@1.0::IOmx",
            "android.hardware.media.omx@1.0::IOmxStore",
            "android.hardware.neuralnetworks@1.0::IDevice",
            "android.hardware.power@1.0::IPower",
            "android.hardware.power.stats@1.0::IPowerStats",
            "android.hardware.sensors@1.0::ISensors",
            "android.hardware.sensors@2.0::ISensors",
            "android.hardware.sensors@2.1::ISensors",
            "android.hardware.vr@1.0::IVr",
            "android.system.suspend@1.0::ISystemSuspend"
    );

    // This must be in sync with Watchdog.AIDL_INTERFACE_PREFIXES_OF_INTEREST.
    private static final String[] AIDL_INTERFACE_PREFIXES_OF_INTEREST = new String[] {
            "android.hardware.audio.core.IModule/",
            "android.hardware.audio.core.IConfig/",
            "android.hardware.audio.effect.IFactory/",
            "android.hardware.biometrics.face.IFace/",
            "android.hardware.biometrics.fingerprint.IFingerprint/",
            "android.hardware.bluetooth.IBluetoothHci/",
            "android.hardware.camera.provider.ICameraProvider/",
            "android.hardware.drm.IDrmFactory/",
            "android.hardware.gnss.IGnss/",
            "android.hardware.graphics.allocator.IAllocator/",
            "android.hardware.graphics.composer3.IComposer/",
            "android.hardware.health.IHealth/",
            "android.hardware.input.processor.IInputProcessor/",
            "android.hardware.light.ILights/",
            "android.hardware.media.c2.IComponentStore/",
            "android.hardware.neuralnetworks.IDevice/",
            "android.hardware.power.IPower/",
            "android.hardware.power.stats.IPowerStats/",
            "android.hardware.sensors.ISensors/",
            "android.hardware.vibrator.IVibrator/",
            "android.hardware.vibrator.IVibratorManager/",
            "android.hardware.wifi.hostapd.IHostapd/",
            "android.hardware.wifi.IWifi/",
            "android.hardware.wifi.supplicant.ISupplicant/",
            "android.system.suspend.ISystemSuspend/",
    };

    // Which native processes to dump into dropbox's stack traces, must be in sync with Watchdog
    // lib.
    private static final String[] NATIVE_STACKS_OF_INTEREST = new String[] {
        "/system/bin/audioserver",
        "/system/bin/cameraserver",
        "/system/bin/drmserver",
        "/system/bin/idmap2d",
        "/system/bin/mediadrmserver",
        "/system/bin/mediaserver",
        "/system/bin/netd",
        "/system/bin/sdcard",
        "/system/bin/servicemanager",
        "/system/bin/surfaceflinger",
        "/system/bin/vold",
        "media.extractor", // system/bin/mediaextractor
        "media.metrics", // system/bin/mediametrics
        "media.codec", // vendor/bin/hw/android.hardware.media.omx@1.0-service
        "media.swcodec", // /apex/com.android.media.swcodec/bin/mediaswcodec
        "media.transcoding", // Media transcoding service
        "com.android.bluetooth",  // Bluetooth service
        "/apex/com.android.art/bin/artd",  // ART daemon
        "/apex/com.android.compos/bin/composd",  // CompOS daemon (lazy service)
        "/apex/com.android.os.statsd/bin/statsd",  // Stats daemon
        "/apex/com.android.virt/bin/virtualizationservice",  // Core process in AVF
    };

    /**
     * Executes the shell command and returns the output.
     */
    private String executeCommand(String command, Object... args) throws Exception {
        String fullCommand = String.format(command, args);
        return getDevice().executeShellCommand(fullCommand).strip();
    }

    /**
     * Waits until the car service is ready.
     */
    private void waitForCarServiceReady() throws Exception {
        CommonTestUtils.waitUntil("timed out waiting for car service ",
                DEFAULT_TIMEOUT_SEC, () -> isCarServiceReady());
    }

    private boolean isCarServiceReady() {
        String cmd = "service check car_service";
        try {
            String output = getDevice().executeShellCommand(cmd).strip();
            return !output.endsWith("not found");
        } catch (Exception e) {
            CLog.w("%s failed: %s", cmd, e.getMessage());
        }
        return false;
    }

    @Before
    public void setUp() throws Exception {
        executeCommand("logcat -c");
    }

    /**
     * Read the content of the dumped files.
     * The dump files must be ready before this method is called.
     */
    private List<String> getDumpFiles() throws Exception {
        String dumpString = "ActivityManager: Dumping to ";
        String doneDumpingString = "ActivityManager: Done dumping";

        String logString = executeCommand(
                "logcat -d ActivityManager:I *:S | grep -E '%s|%s'",
                doneDumpingString, dumpString);

        assertWithMessage("ActivityManager logcat output")
                .that(logString).contains(doneDumpingString);

        List<String> dumpFiles = new ArrayList<>();
        int start = logString.indexOf(dumpString);
        while (start != -1) {
            start += dumpString.length();
            int end = logString.indexOf("\n", start);
            if (end == -1) {
                end = logString.length();
            }
            dumpFiles.add(logString.substring(start, end).strip());
            start = logString.indexOf(dumpString, end);
        }
        return dumpFiles;
    }

    private Set<String> getNativePids() throws Exception {
        Set<String> pids = new HashSet<>();
        String pidOut = executeCommand("pidof " + String.join(" ", NATIVE_STACKS_OF_INTEREST));
        if (!pidOut.isEmpty()) {
            pids.addAll(Arrays.asList(pidOut.split("\\s+")));
        }
        return pids;
    }

    private Set<String> getHidlHalPids() throws Exception {
        Set<String> pids = new HashSet<>();
        String lshalResult = executeCommand("lshal -i -p --neat");
        for (String line : lshalResult.split("\n")) {
            String[] fields = line.trim().split("\\s+");
            if (fields.length < 2) {
                continue;
            }
            String interfaceInstance = fields[0];
            int slashIndex = interfaceInstance.indexOf('/');
            String interfaceName = slashIndex != -1
                    ? interfaceInstance.substring(0, slashIndex) : interfaceInstance;

            if (HAL_INTERFACES_OF_INTEREST.contains(interfaceName)) {
                // The last field contains process pid, if process is used by HAL.
                // Otherwise lshal informs that pid is N/A.
                String pid = fields[fields.length - 1];
                if (pid.matches("\\d+")) {
                    pids.add(pid);
                }
            }
        }
        return pids;
    }

    private Set<String> getAidlHalPids() throws Exception {
        Set<String> pids = new HashSet<>();
        String serviceList = executeCommand("service list");
        for (String line : serviceList.split("\n")) {
            String[] parts = line.trim().split("\\s+");
            if (parts.length < 2 || !parts[1].endsWith(":")) {
                continue;
            }
            String serviceName = parts[1].substring(0, parts[1].length() - 1);
            for (String prefix : AIDL_INTERFACE_PREFIXES_OF_INTEREST) {
                if (serviceName.startsWith(prefix)) {
                    String p = executeCommand("dumpsys --pid %s", serviceName);
                    if (p.matches("\\d+")) {
                        pids.add(p);
                        break;
                    }
                }
            }
        }
        return pids;
    }

    @Test
    public void testCarServiceCrashDump() throws Exception {
        String buildType = getDevice().getProperty("ro.build.type");
        // Only run on userdebug devices.
        assumeTrue(buildType.equals("userdebug") || buildType.equals("eng"));
        getDevice().enableAdbRoot();

        Set<String> expectedPids = new HashSet<>();
        String systemServerPid = executeCommand("pidof system_server").strip();
        assertWithMessage("system_server pid").that(systemServerPid).isNotEmpty();
        expectedPids.add(systemServerPid);

        expectedPids.addAll(getNativePids());
        expectedPids.addAll(getHidlHalPids());
        expectedPids.addAll(getAidlHalPids());

        assertWithMessage("Expected process pids").that(expectedPids.size() > 1).isTrue();

        String carServicePid = executeCommand("pidof com.android.car").strip();
        assertWithMessage("com.android.car pid").that(carServicePid).isNotEmpty();
        executeCommand("am crash --user 0 com.android.car");

        // Let the machine run for LOG_READOUT_DELAY_MS to finish dumping.
        RunUtil.getDefault().sleep(LOG_READOUT_DELAY_MS);

        List<String> dumpFiles = getDumpFiles();
        assertWithMessage("dump files").that(dumpFiles).isNotEmpty();

        String dumpFilesJoined = String.join(" ", dumpFiles);
        String catResult = executeCommand("cat %s", dumpFilesJoined);
        assertWithMessage("dumped files content").that(catResult).isNotEmpty();

        List<String> grepLines = new ArrayList<>();
        for (String line : catResult.split("\\n")) {
            if (line.contains("----- pid ") || line.contains("----- dumping pid: ")) {
                grepLines.add(line);
            }
        }
        String grepResult = String.join("\n", grepLines);
        assertWithMessage("list of lines in the dump files including the dumped process pids")
                .that(grepResult).isNotEmpty();
        for (String pid : expectedPids) {
            boolean found = grepResult.contains(String.format("----- pid %s at", pid)) ||
                            grepResult.contains(String.format("----- dumping pid: %s at", pid));

            assertWithMessage("dumped content contains interesting pid: " + pid)
                    .that(found).isTrue();
        }
    }

    @After
    public void tearDown() throws Exception {
        waitForCarServiceReady();
    }
}
