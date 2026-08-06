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

package com.android.server.wm

import android.app.ActivityManagerInternal
import android.app.role.RoleManager
import android.app.role.RoleManager.ROLE_HOME
import android.car.builtin.os.UserManagerHelper
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.hardware.display.DisplayManager
import android.os.UserHandle
import android.util.Pair
import android.view.Display
import android.view.Display.DEFAULT_DISPLAY
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.android.server.LocalServices
import com.android.server.pm.UserManagerInternal
import com.google.common.truth.Truth.assertThat
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.any
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.doReturn
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.stub
import org.mockito.kotlin.verify

/**
 * Unit tests for [CarUserDisplayTopology].
 *
 * Build/Install/Run:
 *  atest FrameworkOptCarServicesTest:CarUserDisplayTopologyTest
 */
@RunWith(AndroidJUnit4::class)
class CarUserDisplayTopologyTest {
    private val displayManager = mock<DisplayManager>()
    private val context = mock<Context> {
        on { getSystemService(DisplayManager::class.java) } doReturn displayManager
    }
    private val amInternal = mock<ActivityManagerInternal>()
    private val atm = mock<ActivityTaskManagerService>()
    private val userManagerInternal = mock<UserManagerInternal>()

    private val topology = CarUserDisplayTopology(context)

    @Before
    fun setUp() {
        atm.mAmInternal = amInternal
        LocalServices.removeServiceForTest(UserManagerInternal::class.java)
        LocalServices.addService(UserManagerInternal::class.java, userManagerInternal)
        topology.init(atm)
    }

    @After
    fun tearDown() {
        LocalServices.removeServiceForTest(UserManagerInternal::class.java)
    }

    @Test
    fun testInit_registersDisplayListener() {
        val displayListener = argumentCaptor<DisplayManager.DisplayListener>().let { captor ->
            verify(displayManager).registerDisplayListener(captor.capture(), any())
            captor.firstValue
        }
        assertThat(displayListener).isNotNull()
    }

    @Test
    fun testDefaultDriverUser_isSystemUser() {
        assertThat(topology.driverUser).isEqualTo(UserManagerHelper.USER_SYSTEM)
    }

    @Test
    fun testHandleCurrentUserSwitching_updatesDriverUserAndClearsMappings() {
        val passengerUserId = 10
        val passengerDisplayId = 100
        topology.setPassengerDisplays(intArrayOf(passengerDisplayId))
        topology.setDisplayAllowListForUser(passengerUserId, intArrayOf(passengerDisplayId))

        assertThat(topology.getUserForDisplay(passengerDisplayId)).isEqualTo(passengerUserId)
        assertThat(topology.getDefaultDisplayForProfileUser(passengerUserId))
            .isEqualTo(passengerDisplayId)

        val newDriverUserId = 11
        topology.handleCurrentUserSwitching(newDriverUserId)

        assertThat(topology.driverUser).isEqualTo(newDriverUserId)
        assertThat(topology.getDefaultDisplayForProfileUser(passengerUserId))
            .isEqualTo(Display.INVALID_DISPLAY)
    }

    @Test
    fun testHandleUserVisibilityChanged_driverInvisible_switchesDriver() {
        val currentDriver = 10
        topology.handleCurrentUserSwitching(currentDriver)

        val targetDriver = 11
        amInternal.stub {
            on { currentAndTargetUserIds } doReturn Pair(currentDriver, targetDriver)
        }

        topology.handleUserVisibilityChanged(currentDriver, false)

        assertThat(topology.driverUser).isEqualTo(targetDriver)
    }

    @Test
    fun testHandleUserVisibilityChanged_nonDriverOrVisible_doesNotSwitchDriver() {
        val currentDriver = 10
        topology.handleCurrentUserSwitching(currentDriver)

        // Non-driver invisible
        topology.handleUserVisibilityChanged(12, false)
        assertThat(topology.driverUser).isEqualTo(currentDriver)

        // Driver visible
        topology.handleUserVisibilityChanged(currentDriver, true)
        assertThat(topology.driverUser).isEqualTo(currentDriver)
    }

    @Test
    fun testHandleUserStopped_removesUserFromAllowlists() {
        val passengerUserId = 10
        val passengerDisplayId = 100
        topology.setPassengerDisplays(intArrayOf(passengerDisplayId))
        topology.setDisplayAllowListForUser(passengerUserId, intArrayOf(passengerDisplayId))

        assertThat(topology.getUserForDisplay(passengerDisplayId)).isEqualTo(passengerUserId)
        assertThat(topology.getDefaultDisplayForProfileUser(passengerUserId))
            .isEqualTo(passengerDisplayId)

        topology.handleUserStopped(passengerUserId)

        assertThat(topology.getDefaultDisplayForProfileUser(passengerUserId))
            .isEqualTo(Display.INVALID_DISPLAY)
    }

    @Test
    fun testSetPassengerDisplays_setsAndUpdatesPassengerDisplays() {
        val displayIds = intArrayOf(10, 11)
        topology.setPassengerDisplays(displayIds)

        assertThat(topology.passengerDisplays).containsExactly(10, 11).inOrder()
    }

    @Test
    fun testSetPassengerDisplays_removesOldDisplayMappings() {
        val passengerUserId = 100
        val display1 = 10
        val display2 = 11
        topology.setPassengerDisplays(intArrayOf(display1, display2))
        topology.setDisplayAllowListForUser(passengerUserId, intArrayOf(display1, display2))

        // Update passenger displays removing display1
        topology.setPassengerDisplays(intArrayOf(display2))

        assertThat(topology.passengerDisplays).containsExactly(display2)
        // display1 removed from mappings
        userManagerInternal.stub {
            on { getUserAssignedToDisplay(display1) } doReturn UserManagerHelper.USER_NULL
        }
        assertThat(topology.getUserForDisplay(display1)).isEqualTo(UserManagerHelper.USER_NULL)
    }

    @Test
    fun testSetDisplayAllowListForUser_assignsProfileUserAndDefaultDisplay() {
        val passengerUserId = 10
        val passengerDisplay1 = 100
        val passengerDisplay2 = 101
        topology.setPassengerDisplays(intArrayOf(passengerDisplay1, passengerDisplay2))
        topology.setDisplayAllowListForUser(
            passengerUserId, intArrayOf(passengerDisplay1, passengerDisplay2)
        )

        assertThat(topology.getUserForDisplay(passengerDisplay1)).isEqualTo(passengerUserId)
        assertThat(topology.getUserForDisplay(passengerDisplay2)).isEqualTo(passengerUserId)
        assertThat(topology.getDefaultDisplayForProfileUser(passengerUserId))
            .isEqualTo(passengerDisplay1)
    }

    @Test
    fun testSetDisplayAllowListForUser_driverUser_clearsProfileUserMapping() {
        val driverUserId = topology.driverUser
        val passengerDisplayId = 100
        val otherUserId = 20
        topology.setPassengerDisplays(intArrayOf(passengerDisplayId))
        topology.setDisplayAllowListForUser(otherUserId, intArrayOf(passengerDisplayId))

        assertThat(topology.getUserForDisplay(passengerDisplayId)).isEqualTo(otherUserId)

        topology.setDisplayAllowListForUser(driverUserId, intArrayOf(passengerDisplayId))

        userManagerInternal.stub {
            on { getUserAssignedToDisplay(passengerDisplayId) } doReturn driverUserId
        }
        assertThat(topology.getUserForDisplay(passengerDisplayId)).isEqualTo(driverUserId)
    }

    @Test
    fun testSetDisplayAllowListForUser_emptyArray_clearsUser() {
        val passengerUserId = 10
        val passengerDisplayId = 100
        topology.setPassengerDisplays(intArrayOf(passengerDisplayId))
        topology.setDisplayAllowListForUser(passengerUserId, intArrayOf(passengerDisplayId))

        topology.setDisplayAllowListForUser(passengerUserId, intArrayOf())

        assertThat(topology.getDefaultDisplayForProfileUser(passengerUserId))
            .isEqualTo(Display.INVALID_DISPLAY)
    }

    @Test
    fun testGetUserForDisplay_notInProfileMapping_fallsBackToUserManagerInternal() {
        val displayId = 5
        val expectedUserId = 10
        userManagerInternal.stub {
            on { getUserAssignedToDisplay(displayId) } doReturn expectedUserId
        }

        assertThat(topology.getUserForDisplay(displayId)).isEqualTo(expectedUserId)
    }

    @Test
    fun testGetMainDisplayAssignedToUser_delegatesToUserManagerInternal() {
        val userId = 10
        val expectedDisplayId = 2
        userManagerInternal.stub {
            on { getMainDisplayAssignedToUser(userId) } doReturn expectedDisplayId
        }

        assertThat(topology.getMainDisplayAssignedToUser(userId)).isEqualTo(expectedDisplayId)
    }

    @Test
    fun testOnDisplayRemoved_updatesProfileUserConfigAndPassengerDisplays() {
        val displayListener = argumentCaptor<DisplayManager.DisplayListener>().let { captor ->
            verify(displayManager).registerDisplayListener(captor.capture(), any())
            captor.firstValue
        }
        val passengerUserId = 100
        val displayId = 10
        topology.setPassengerDisplays(intArrayOf(displayId))
        topology.setDisplayAllowListForUser(passengerUserId, intArrayOf(displayId))

        assertThat(topology.passengerDisplays).containsExactly(displayId)
        assertThat(topology.getUserForDisplay(displayId)).isEqualTo(passengerUserId)

        displayListener.onDisplayRemoved(displayId)

        assertThat(topology.passengerDisplays).isEmpty()
        assertThat(topology.getDefaultDisplayForProfileUser(passengerUserId))
            .isEqualTo(Display.INVALID_DISPLAY)
    }

    @Test
    fun testGetUserForDisplay_canRouteTheActivity_homeActivity_returnsFalse() {
        val homeActivity = ComponentName(HOME_PACKAGE_NAME, HOME_ACTIVITY_NAME)
        val roleManager = mock<RoleManager> {
            on {
                getRoleHoldersAsUser(eq(ROLE_HOME), any<UserHandle>())
            } doReturn listOf(HOME_PACKAGE_NAME)
        }
        val resolveInfo = ResolveInfo()
        resolveInfo.activityInfo = ActivityInfo().apply {
            packageName = HOME_PACKAGE_NAME
            name = HOME_ACTIVITY_NAME
        }
        val packageManager = mock<PackageManager> {
            on {
                queryIntentActivitiesAsUser(any<Intent>(), any<Int>(), any<UserHandle>())
            } doReturn listOf(resolveInfo)
        }
        context.stub {
            on { getPackageManager() } doReturn packageManager
            on { getSystemService(RoleManager::class.java) } doReturn roleManager
        }
        val launchUtils = CarLaunchUtils(context).apply { init(atm) }

        val userId = topology.getUserForDisplay(DEFAULT_DISPLAY)

        assertThat(launchUtils.canRouteTheActivity(homeActivity, userId)).isFalse()
    }

    private companion object {
        const val HOME_PACKAGE_NAME = "com.example.home"
        const val HOME_ACTIVITY_NAME = "com.example.home.HomeActivity"
    }
}
