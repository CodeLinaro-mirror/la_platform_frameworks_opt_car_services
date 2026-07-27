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

package com.android.car.rotary;

import static com.google.common.truth.Truth.assertWithMessage;

import static org.junit.Assume.assumeTrue;

import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.ComponentName;
import android.content.Intent;
import android.view.KeyEvent;
import android.view.accessibility.AccessibilityManager;

import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.Condition;
import androidx.test.uiautomator.Configurator;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject;
import androidx.test.uiautomator.UiObjectNotFoundException;
import androidx.test.uiautomator.UiSelector;
import androidx.test.uiautomator.Until;

import com.android.compatibility.common.util.PollingCheck;
import com.android.compatibility.common.util.SystemUtil;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;

/**
 * This test opens KitchenSink and verifies that ActivityResolver is supported by rotary controller.
 * The test injects TAB KeyEvents to simulate rotary rotation events because the way RotaryService
 * handles rotary rotation events is similar to the way Android framework handles TAB KeyEvent.
 */
public final class ActivityResolverTest {

    private static final long WAIT_TIMEOUT_MS = 3_000;
    private static final long POLLING_CHECK_TIMEOUT_MILLIS = 10000L;
    private static final String TRIGGER_ACTIVITY_RESOLVER_RESOURCE_ID =
            "com.google.android.car.kitchensink:id/trigger_activity_resolver";
    private static final ComponentName ROTARY_SERVICE_COMPONENT_NAME =
            ComponentName.unflattenFromString("com.android.car.rotary/.RotaryService");

    private static final String KITCHEN_SINK_APP = "com.google.android.car.kitchensink";
    private static final String ACTIVITY_RESOLVER_APP = "com.android.car.activityresolver";

    private static final UiAutomation sUiAutomation =
            InstrumentationRegistry.getInstrumentation().getUiAutomation(
                    UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);

    private Instrumentation mInstrumentation;
    private UiDevice mDevice;
    private AccessibilityManager mAccessibilityManager;

    @Before
    public void setUp() throws Exception {
        mInstrumentation = InstrumentationRegistry.getInstrumentation();
        mAccessibilityManager = mInstrumentation.getContext().getSystemService(
                AccessibilityManager.class);

        // If this flag is not set, RotaryService will be killed. See (b/421487382).
        Configurator configurator = Configurator.getInstance();
        configurator.setUiAutomationFlags(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
        mDevice = UiDevice.getInstance(mInstrumentation);

        closeKitchenSink();

        assumeHasRotaryService();

        launchResolverActivity();

        // RotaryService might be killed by other tests using UiAutomation without
        // FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES flag.
        PollingCheck.waitFor(POLLING_CHECK_TIMEOUT_MILLIS, () -> isRotaryServiceRunning(),
                "RotaryService is not running yet");
    }

    @After
    public void tearDown() throws IOException {
        closeKitchenSink();
    }

    private void closeKitchenSink() throws IOException {
        mDevice.executeShellCommand(String.format("am force-stop %s", ACTIVITY_RESOLVER_APP));
        mDevice.wait(Until.gone(By.pkg(ACTIVITY_RESOLVER_APP)), WAIT_TIMEOUT_MS);
        mDevice.executeShellCommand(String.format("am force-stop %s", KITCHEN_SINK_APP));
        mDevice.waitForIdle();
    }

    @Test
    public void testListItemFocusable_threeItems() throws UiObjectNotFoundException, IOException {
        assumeTrue(hasThreeListItems());

        // Press TAB key to focus first list item
        mDevice.pressKeyCode(KeyEvent.KEYCODE_TAB);
        UiObject listItem1 = mDevice.findObject(new UiSelector()
                .className(android.widget.LinearLayout.class).focusable(true).instance(0));
        waitAndAssertFocused(listItem1);

        mDevice.pressKeyCode(KeyEvent.KEYCODE_TAB);
        UiObject listItem2 = mDevice.findObject(new UiSelector()
                .className(android.widget.LinearLayout.class).focusable(true).instance(1));
        waitAndAssertFocused(listItem2);

        mDevice.pressKeyCode(KeyEvent.KEYCODE_TAB);
        UiObject listItem3 = mDevice.findObject(new UiSelector()
                .className(android.widget.LinearLayout.class).focusable(true).instance(2));
        waitAndAssertFocused(listItem3);

        mDevice.pressKeyCode(KeyEvent.KEYCODE_TAB);
        // The focus shouldn't move since it has reached the last item.
        waitAndAssertFocused(listItem3);
    }

    @Test
    public void testListItemFocusable_twoItems() throws UiObjectNotFoundException, IOException {
        assumeTrue(!hasThreeListItems());

        // Use TAB to skip the hidden TabWidget and anchor focus on the action buttons.
        mDevice.pressKeyCode(KeyEvent.KEYCODE_TAB);
        mDevice.waitForIdle();

        // Why two DPAD_UP presses are needed: Because the action buttons are enabled in
        // twoItems mode, the initial TAB press bypasses the list and jumps straight to
        // the "Just once" button. We use DPAD_UP twice to reverse back up the view
        // hierarchy and properly place focus on the first list item so we can proceed
        // with the test actions sequentially.
        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_UP);
        mDevice.waitForIdle();
        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_UP);
        UiObject listItem1 = mDevice.findObject(new UiSelector()
                .className(android.widget.LinearLayout.class).focusable(true).instance(0));
        waitAndAssertFocused(listItem1);

        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_DOWN);
        UiObject listItem2 = mDevice.findObject(new UiSelector()
                .className(android.widget.LinearLayout.class).focusable(true).instance(1));
        waitAndAssertFocused(listItem2);

        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_DOWN);
        UiObject justOnceButton = mDevice.findObject(new UiSelector()
                .resourceId("android:id/button_once").enabled(true));
        waitAndAssertFocused(justOnceButton);

        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_DOWN);
        UiObject alwaysButton = mDevice.findObject(new UiSelector()
                .resourceId("android:id/button_always").enabled(true));
        waitAndAssertFocused(alwaysButton);
    }

    @Test
    public void testActionButtonsNotFocusable_threeItems()
            throws UiObjectNotFoundException, IOException {
        assumeTrue(hasThreeListItems());

        // The two buttons should be disabled if the test activity is never opened by
        // ActivityResolver.
        UiObject justOnceButton = mDevice.findObject(new UiSelector()
                .resourceId("android:id/button_once").enabled(false));
        assertWithMessage("Failed to find the disabled justOnceButton")
                .that(justOnceButton.exists())
                .isTrue();

        UiObject alwaysButton = mDevice.findObject(new UiSelector()
                .resourceId("android:id/button_always").enabled(false));
        assertWithMessage("Failed to find the disabled alwaysButton")
                .that(alwaysButton.exists())
                .isTrue();
    }

    @Test
    public void testClickListItem_threeItems() throws UiObjectNotFoundException, IOException {
        assumeTrue(hasThreeListItems());

        // Press TAB key to focus first list item
        mDevice.pressKeyCode(KeyEvent.KEYCODE_TAB);

        UiObject listItem = mDevice.findObject(new UiSelector()
                .className(android.widget.LinearLayout.class).focused(true));
        waitAndAssertFocused(listItem);

        // Simulate rotary click on the focused listItem.
        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_CENTER);

        // After rotary click, the list will be re-layouted, and the listItem will lose focus.
        // As a result, Android framework will focus on the first focusable & enabled view in app
        // window, which is the justOnceButton.
        UiObject justOnceButton = mDevice.findObject(new UiSelector()
                .resourceId("android:id/button_once").enabled(true));
        waitAndAssertFocused(justOnceButton);

        // Simulate rotary clockwise rotation.
        mDevice.pressKeyCode(KeyEvent.KEYCODE_TAB);
        UiObject alwaysButton = mDevice.findObject(new UiSelector()
                .resourceId("android:id/button_always").enabled(true));
        waitAndAssertFocused(alwaysButton);

        // Currently, the focus is on the Always button. Send four DPAD_UP events to move the focus
        // back up to the first element of the list.
        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_UP);
        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_UP);
        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_UP);
        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_UP);

        UiObject listItem1 = mDevice.findObject(new UiSelector()
                .className(android.widget.LinearLayout.class).focusable(true).instance(0));
        waitAndAssertFocused(listItem1);

        // Simulate rotary click on the listItem.
        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_CENTER);

        // Verify that clicking the list item successfully closes the ActivityResolver.
        assertWithMessage("ActivityResolver failed to close after clicking the list item")
                .that(justOnceButton.waitUntilGone(WAIT_TIMEOUT_MS))
                .isTrue();
    }

    @Test
    public void testClickListItem_twoItems() throws UiObjectNotFoundException, IOException {
        assumeTrue(!hasThreeListItems());

        // Use TAB to skip the hidden TabWidget and anchor focus on the action buttons.
        mDevice.pressKeyCode(KeyEvent.KEYCODE_TAB);
        mDevice.waitForIdle();

        // Why two DPAD_UP presses are needed: Because the action buttons are enabled in
        // twoItems mode, the initial TAB press bypasses the list and jumps straight to
        // the "Just once" button. We use DPAD_UP twice to reverse back up the view
        // hierarchy and properly place focus on the first list item so we can proceed
        // with the test actions sequentially.
        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_UP);
        mDevice.waitForIdle();
        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_UP);

        UiObject listItem1 = mDevice.findObject(new UiSelector()
                .className(android.widget.LinearLayout.class).focusable(true).instance(0));
        waitAndAssertFocused(listItem1);

        // Bind a reference to an ActivityResolver-specific UI element
        // to verify whether the dialogue successfully closes after the item click.
        UiObject justOnceButton = mDevice.findObject(new UiSelector()
                .resourceId("android:id/button_once").enabled(true));

        // Simulate rotary click to select and launch the alternative item.
        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_CENTER);

        // Verify that clicking the list item successfully closes the ActivityResolver.
        assertWithMessage("ActivityResolver failed to close after clicking the list item")
                .that(justOnceButton.waitUntilGone(WAIT_TIMEOUT_MS))
                .isTrue();
    }

    @Test
    public void testClickJustOnceButton_twoItems() throws UiObjectNotFoundException, IOException {
        assumeTrue(!hasThreeListItems());

        // Use TAB to skip the hidden TabWidget and anchor focus on the action buttons.
        mDevice.pressKeyCode(KeyEvent.KEYCODE_TAB);

        UiObject justOnceButton = mDevice.findObject(new UiSelector()
                .resourceId("android:id/button_once").enabled(true));
        waitAndAssertFocused(justOnceButton);

        // Simulate rotary click on the justOnceButton to confirm the intent.
        mDevice.pressKeyCode(KeyEvent.KEYCODE_DPAD_CENTER);

        // Verify that clicking the button successfully closes the ActivityResolver.
        assertWithMessage("ActivityResolver failed to close after clicking the Just once button")
                .that(justOnceButton.waitUntilGone(WAIT_TIMEOUT_MS))
                .isTrue();
    }

    private boolean hasThreeListItems() {
        // If a test activity has been launched by ActivityResolver before, the "Just once" button
        // and "Always" button will be enabled, and the list will only show two items.
        // Otherwise, the two buttons will be disabled and the list will show all three items.
        // So the test will be different depending on whether it is the first time to run or not.
        //
        // Wait for the ActivityResolver to actually render on screen before instantly querying.
        UiObject listItem1 = mDevice.findObject(new UiSelector()
                .className(android.widget.LinearLayout.class).focusable(true).instance(0));
        boolean loaded = listItem1.waitForExists(WAIT_TIMEOUT_MS);
        assertWithMessage("ActivityResolver failed to render on screen")
                .that(loaded)
                .isTrue();

        UiObject listItem3 = mDevice.findObject(new UiSelector()
                .className(android.widget.LinearLayout.class).focusable(true).instance(2));
        return listItem3.exists();
    }

    private void launchResolverActivity() throws UiObjectNotFoundException {
        // Open KitchenSink > Activity Resolver
        Intent intent = mInstrumentation
                .getContext()
                .getPackageManager()
                .getLaunchIntentForPackage(KITCHEN_SINK_APP);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        intent.putExtra("select", "activity resolver");
        mInstrumentation.getContext().startActivity(intent);
        mDevice.waitForIdle();

        UiObject button = mDevice.findObject(new UiSelector().resourceId(
                TRIGGER_ACTIVITY_RESOLVER_RESOURCE_ID));
        button.click();
        mDevice.waitForIdle();
    }

    private void assumeHasRotaryService() {
        assumeTrue("Rotary service not enabled; skipping test",
                mAccessibilityManager.getInstalledAccessibilityServiceList().stream().anyMatch(
                        accessibilityServiceInfo ->
                                ROTARY_SERVICE_COMPONENT_NAME.equals(
                                        accessibilityServiceInfo.getComponentName())));
    }

    private void waitAndAssertFocused(UiObject view) throws UiObjectNotFoundException {
        mDevice.waitForIdle();
        mDevice.wait(isViewFocused(view), WAIT_TIMEOUT_MS);
        assertWithMessage("The view " + view + " should be focused")
                .that(view.isFocused())
                .isTrue();
    }

    private static Condition<UiDevice, Boolean> isViewFocused(UiObject view) {
        return unusedDevice -> {
            try {
                return view.isFocused();
            } catch (UiObjectNotFoundException e) {
                throw new RuntimeException(e);
            }
        };
    }

    private static Boolean isRotaryServiceRunning() {
        try {
            String output = SystemUtil.runShellCommand(sUiAutomation, "dumpsys activity service "
                    + ROTARY_SERVICE_COMPONENT_NAME.flattenToShortString());
            // Wait for RotaryService to be recreated and running in case it was killed by other
            // tests using UiAutomation.
            // When it is running, the dumpsys result is like:
            // SERVICE com.android.car.rotary/.RotaryService 898025b pid=2101 user=10
            // Otherwise, the dumpsys result is like:
            // SERVICE com.android.car.rotary/.RotaryService 19f3b7e pid=(not running))
            return output.contains("user");

        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }
}
