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

import android.annotation.Hide;
import android.annotation.NonNull;
import android.content.pm.ActivityInfo;
import android.view.Display;

/**
 * Security handler responsible for preventing unprivileged or untrusted background applications
 * from launching their activities onto private or untrusted virtual displays.
 * If an unprivileged launch is detected targeting an untrusted display area, this handler
 * intercepts and redirects it back onto the Default Display for security sandboxing.
 */
@Hide
public class CarLaunchHandlerVirtualDisplaySecurity implements CarLaunchHandler {

    private final CarLaunchUtils mLaunchUtils;

    public CarLaunchHandlerVirtualDisplaySecurity(CarLaunchUtils launchUtils) {
        mLaunchUtils = launchUtils;
    }

    @Override
    public void handleLaunch(@NonNull CarLaunchRequestContext context,
            @NonNull LaunchParamsController.LaunchParams outParams) {

        // If a routing handler already set the display area, skip.
        if (outParams.mPreferredTaskDisplayArea != null) {
            return;
        }

        if (context.resolvedOriginalDisplayArea() == null
                && context.task() == null
                && context.source() != null
                && !context.source().mDisplayContent.isTrusted()
                && (context.source().info == null
                        || (context.source().info.flags & ActivityInfo.FLAG_ALLOW_EMBEDDED) == 0)) {

            outParams.mPreferredTaskDisplayArea = mLaunchUtils.getDefaultTaskDisplayAreaOnDisplay(
                    Display.DEFAULT_DISPLAY);
        }
    }
}
