package com.libremobileos.freeform.server.ui

import android.app.PendingIntent

data class AppConfig(
    val packageName: String,
    val activityName: String,
    val pendingIntent: PendingIntent?,
    val userId: Int,
    val taskId: Int,
) {
    val id: String get() = "$packageName,$activityName,$userId"
}
