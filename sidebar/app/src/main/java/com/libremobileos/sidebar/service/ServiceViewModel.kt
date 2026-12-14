package com.libremobileos.sidebar.service

import android.app.Application
import android.app.prediction.AppPredictionContext
import android.app.prediction.AppPredictionManager
import android.app.prediction.AppPredictor
import android.app.prediction.AppTarget
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.Intent.ACTION_PROFILE_AVAILABLE
import android.content.Intent.ACTION_PROFILE_UNAVAILABLE
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import android.content.pm.LauncherApps
import android.os.Handler
import android.os.HandlerExecutor
import android.os.UserHandle
import android.os.UserManager
import androidx.appcompat.content.res.AppCompatResources
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.bean.AppInfo
import com.libremobileos.sidebar.room.DatabaseRepository
import com.libremobileos.sidebar.ui.sidebar.SidebarSettingsActivity
import com.libremobileos.sidebar.utils.Logger
import com.libremobileos.sidebar.utils.isSidebarUserAllowed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * @author KindBrave
 * @since 2023/8/25
 */
class ServiceViewModel(private val application: Application): AndroidViewModel(application) {
    private val logger = Logger("ServiceViewModel")

    private val repository = DatabaseRepository(application)

    val sidebarAppListFlow: StateFlow<List<AppInfo>>
        get() = _sidebarAppList.asStateFlow()
    private val _sidebarAppList = MutableStateFlow<List<AppInfo>>(emptyList())

    private val predictedTargets = MutableStateFlow<List<AppTarget>>(emptyList())
    private val appListRevision = MutableStateFlow(0)

    private val appContext = application.applicationContext
    private val launcherApps = application.getSystemService(Context.LAUNCHER_APPS_SERVICE)!! as LauncherApps
    private val appPredictionManager = application.getSystemService(AppPredictionManager::class.java)
    private val userManager = application.getSystemService(UserManager::class.java)!!
    private val sharedPrefs = appContext.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)

    private var appPredictor: AppPredictor? = null
    private val handlerExecutor = HandlerExecutor(Handler())
    private var callbacksRegistered = false
    private var showPredictedApps = sharedPrefs.getBoolean(KEY_SHOW_PREDICTED_APPS, true)
        set(value) {
            if (field == value) return
            field = value
            if (value) {
                registerAppPredictionCallback()
            } else {
                unregisterAppPredictionCallback()
            }
        }

    val allAppActivity = AppInfo(
        "",
        AppCompatResources.getDrawable(appContext, R.drawable.ic_all)!!,
        ALL_APP_PACKAGE,
        ALL_APP_ACTIVITY,
        0
    )

    private val launcherAppsCallback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(packageName: String, user: UserHandle) = refreshApps()

        override fun onPackageAdded(packageName: String, user: UserHandle) = refreshApps()

        override fun onPackageChanged(packageName: String, user: UserHandle) = refreshApps()

        override fun onPackagesAvailable(
            packageNames: Array<out String>?,
            user: UserHandle?,
            replacing: Boolean
        ) = refreshApps()

        override fun onPackagesUnavailable(
            packageNames: Array<out String>?,
            user: UserHandle?,
            replacing: Boolean
        ) = refreshApps()
    }

    private val appPredictionCallback = object : AppPredictor.Callback {
        override fun onTargetsAvailable(targets: List<AppTarget>) {
            if (showPredictedApps) predictedTargets.value = targets
        }
    }

    private val userProfileReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = refreshApps()
    }

    private fun refreshApps() {
        appListRevision.update { it + 1 }
    }

    private val sharedPrefsListener = object : OnSharedPreferenceChangeListener {
        override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
            when (key) {
                KEY_SHOW_PREDICTED_APPS -> {
                    showPredictedApps = sharedPrefs.getBoolean(KEY_SHOW_PREDICTED_APPS, true)
                }
            }
        }
    }

    companion object {
        private const val ALL_APP_PACKAGE = "com.libremobileos.sidebar"
        private const val ALL_APP_ACTIVITY = "com.libremobileos.sidebar.ui.all_app.AllAppActivity"
        private const val MAX_PREDICTED_APPS = 6
        const val KEY_SHOW_PREDICTED_APPS = "sidebar_show_predicted_apps"
    }

    init {
        logger.d("init")
    }

    fun registerCallbacks() {
        if (callbacksRegistered) return
        logger.d("registerCallbacks")
        initSidebarAppList()
        launcherApps.registerCallback(launcherAppsCallback)
        if (showPredictedApps) registerAppPredictionCallback()
        sharedPrefs.registerOnSharedPreferenceChangeListener(sharedPrefsListener)
        registerUserProfileReceiver()
        callbacksRegistered = true
    }

    fun unregisterCallbacks() {
        if (!callbacksRegistered) return
        logger.d("unregisterCallbacks")
        launcherApps.unregisterCallback(launcherAppsCallback)
        sharedPrefs.unregisterOnSharedPreferenceChangeListener(sharedPrefsListener)
        if (showPredictedApps) unregisterAppPredictionCallback()
        appContext.unregisterReceiver(userProfileReceiver)
        viewModelScope.coroutineContext.cancelChildren()
        callbacksRegistered = false
    }

    fun destroy() {
        logger.d("destroy")
        runCatching { viewModelScope.cancel() }
    }

    fun openSidebarSettings() {
        appContext.startActivity(
            Intent(appContext, SidebarSettingsActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }

    private fun registerAppPredictionCallback() {
        if (appPredictionManager == null) {
            logger.e("appPredictionManager is null!")
            return
        }
        appPredictor = appPredictionManager.createAppPredictionSession(
            AppPredictionContext.Builder(appContext)
                .setUiSurface("hotseat")
                .setPredictedTargetCount(MAX_PREDICTED_APPS)
                .build()
        ).apply {
            registerPredictionUpdates(handlerExecutor, appPredictionCallback)
            requestPredictionUpdate()
        }
    }

    private fun unregisterAppPredictionCallback() {
        appPredictor?.unregisterPredictionUpdates(appPredictionCallback)
        appPredictor?.destroy()
        appPredictor = null
        predictedTargets.value = emptyList()
    }

    private fun registerUserProfileReceiver() {
        appContext.registerReceiverAsUser(
            userProfileReceiver,
            UserHandle.CURRENT,
            IntentFilter().apply {
                addAction(ACTION_PROFILE_AVAILABLE)
                addAction(ACTION_PROFILE_UNAVAILABLE)
            },
            null,
            null
        )
    }

    private fun initSidebarAppList() {
        viewModelScope.launch(Dispatchers.IO) {
            combine(repository.getAllSidebarAppsByFlow(), predictedTargets, appListRevision) {
                pinnedRows, predictions, _ ->
                val pins = pinnedRows.orEmpty()
                val pinnedPackages = pins.mapTo(mutableSetOf()) { it.packageName to it.userId }
                val pinned = pins.mapNotNull { pin ->
                    resolveApp(pin.packageName, pin.activityName, pin.userId)
                }
                val suggested = predictions.asSequence()
                    .distinctBy { it.packageName to it.user.identifier }
                    .filterNot { (it.packageName to it.user.identifier) in pinnedPackages }
                    .mapNotNull { resolveApp(it.packageName, it.className, it.user.identifier, true) }
                    .take(MAX_PREDICTED_APPS)
                    .toList()
                pinned + suggested
            }.collect { _sidebarAppList.value = it }
        }
    }

    private fun resolveApp(
        packageName: String,
        activityName: String?,
        userId: Int,
        allowAnyActivity: Boolean = false,
    ): AppInfo? = runCatching {
        if (!userManager.isSidebarUserAllowed(userId)) return@runCatching null
        val activities = launcherApps.getActivityList(packageName, UserHandle.of(userId))
        val activity = activities.firstOrNull { it.componentName.className == activityName }
            ?: (if (allowAnyActivity) activities.firstOrNull() else null)
            ?: return@runCatching null
        AppInfo(
            activity.label.toString(),
            activity.getBadgedIcon(0),
            activity.componentName.packageName,
            activity.componentName.className,
            userId,
        )
    }.onFailure { logger.w("Could not resolve sidebar app $packageName for user $userId: $it") }
        .getOrNull()
}
