/*
 * SPDX-FileCopyrightText: 2026 ASCP OS
 * SPDX-License-Identifier: Apache-2.0
 */
package com.libremobileos.sidebar.app

import android.content.Context
import android.content.Intent
import com.libremobileos.sidebar.bean.AppInfo

internal object SidebarAppLauncher {
    private const val PACKAGE = "com.libremobileos.freeform"
    private const val ACTION = "com.libremobileos.freeform.START_FREEFORM"

    fun open(context: Context, app: AppInfo) {
        context.sendBroadcast(Intent(ACTION).apply {
            setPackage(PACKAGE)
            putExtra("packageName", app.packageName)
            putExtra("activityName", app.activityName)
            putExtra("userId", app.userId)
        })
    }
}
