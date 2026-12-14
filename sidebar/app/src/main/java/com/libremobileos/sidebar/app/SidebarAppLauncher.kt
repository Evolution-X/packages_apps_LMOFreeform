/*
 * SPDX-FileCopyrightText: 2026 ASCP OS
 * SPDX-License-Identifier: Apache-2.0
 */
package com.libremobileos.sidebar.app

import android.content.Context
import android.content.Intent
import com.libremobileos.sidebar.bean.AppInfo

internal object SidebarAppLauncher {
    private const val ACTION = "com.libremobileos.sidebar.action.OPEN_FLOATING_APP"

    fun open(context: Context, app: AppInfo) {
        context.sendBroadcast(Intent(ACTION).apply {
            setPackage("com.android.systemui")
            putExtra("packageName", app.packageName)
            putExtra("activityName", app.activityName)
            putExtra("userId", app.userId)
        })
    }
}
