/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-FileCopyrightText: 2025 The Calyx Institute
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.IntentCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.aurora.extensions.getPackageName
import com.aurora.gplayapi.ReleaseInfo
import com.aurora.gplayapi.SelfUpdateManager
import com.aurora.store.R
import com.aurora.store.compose.composition.LocalNetworkStatus
import com.aurora.store.compose.composition.LocalUI
import com.aurora.store.compose.composition.UI
import com.aurora.store.compose.navigation.NavDisplay
import com.aurora.store.compose.navigation.Screen
import com.aurora.store.compose.theme.AuroraTheme
import com.aurora.store.compose.ui.dialog.HostsCheckDialog
import com.aurora.store.compose.ui.dialog.RootRecommendationDialog
import com.aurora.store.compose.ui.dialog.UpdateAvailableDialog
import com.aurora.store.compose.ui.lock.AppLockScreen
import com.aurora.store.data.AppLockManager
import com.aurora.store.data.helper.DownloadHelper
import com.aurora.store.data.installer.AppInstaller
import com.aurora.store.data.model.Installer
import com.aurora.store.data.model.NetworkStatus
import com.aurora.store.data.providers.NetworkProvider
import com.aurora.store.data.receiver.MigrationReceiver
import com.aurora.store.util.AppLockAuthenticator
import com.aurora.store.util.HostsBlockerChecker
import com.aurora.store.util.HostsCheckResult
import com.aurora.store.util.PackageUtil
import com.aurora.store.util.Preferences
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@AndroidEntryPoint
class ComposeActivity : FragmentActivity() {

    @Inject lateinit var networkProvider: NetworkProvider

    @Inject lateinit var appLockManager: AppLockManager

    @Inject lateinit var downloadHelper: DownloadHelper

    override fun onCreate(savedInstanceState: Bundle?) {
        MigrationReceiver.runMigrationsIfRequired(this)
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        intent.setExtrasClassLoader(Screen::class.java.classLoader)

        // --- חסימת דיפ-לינקים לאפליקציות לא מאושרות ---
        val targetPackage = intent.getPackageName()
        if (targetPackage != null &&
            com.aurora.gplayapi.WhitelistManager.authorizedPackages.isNotEmpty() &&
            !com.aurora.gplayapi.WhitelistManager.isAuthorized(targetPackage)
        ) {
            android.widget.Toast.makeText(this, "אפליקציה זו אינה מורשית", android.widget.Toast.LENGTH_LONG).show()
            finish()
            return
        }
        // ---------------------------------------------

        val startDestination = resolveStartDestination()

        val localUI = when {
            PackageUtil.isTv(this) -> UI.TV
            else -> UI.DEFAULT
        }

        setContent {
            val networkStatus by networkProvider.status.collectAsStateWithLifecycle(
                initialValue = NetworkStatus.AVAILABLE
            )
            AuroraTheme {
                var lockState by remember {
                    mutableStateOf(
                        if (appLockManager.shouldLock(this@ComposeActivity)) {
                            LockState.AUTHENTICATING
                        } else {
                            LockState.UNLOCKED
                        }
                    )
                }

                var availableUpdate by remember { mutableStateOf<ReleaseInfo?>(null) }
                var showRootPrompt by remember { mutableStateOf(false) }
                var hostsCheckResult by remember { mutableStateOf<HostsCheckResult?>(null) }
                var isFixingHosts by remember { mutableStateOf(false) }
                var hostsStatusMessage by remember { mutableStateOf<String?>(null) }
                var isShizukuAvailable by remember { mutableStateOf(false) }

                LaunchedEffect(Unit) {
                    val currentVersion = BuildConfig.VERSION_NAME
                    val includeBeta = Preferences.getBoolean(this@ComposeActivity, Preferences.PREFERENCE_INCLUDE_BETA_UPDATES, false)
                    val release = SelfUpdateManager.checkForUpdates(currentVersion, includeBeta)
                    if (release != null) {
                        availableUpdate = release
                    }

                    // בדיקת זיהוי Root ברקע (על Dispatchers.IO כדי לא להקפיא את ה-UI)
                    withContext(Dispatchers.IO) {
                        val alreadyPrompted = Preferences.getBoolean(
                            this@ComposeActivity,
                            Preferences.PREFERENCE_ROOT_INSTALLER_PROMPTED,
                            false
                        )
                        val currentInstaller = AppInstaller.getCurrentInstaller(this@ComposeActivity)

                        // נשאל רק אם עדיין לא שאלנו, ומצב ההתקנה אינו כבר Root או Shizuku
                        if (!alreadyPrompted && currentInstaller != Installer.ROOT && currentInstaller != Installer.SHIZUKU) {
                            if (AppInstaller.hasRootAccess()) {
                                isShizukuAvailable = AppInstaller.hasShizukuOrSui(this@ComposeActivity) && AppInstaller.hasShizukuPerm()
                                showRootPrompt = true
                            }
                        }
                    }
                }

                // בדיקה מהירה של קובץ hosts במקביל (לא ממתין לפסק זמן של בדיקת עדכונים מ-GitHub)
                LaunchedEffect(Unit) {
                    withContext(Dispatchers.IO) {
                        val hostsCheck = HostsBlockerChecker.checkHosts(this@ComposeActivity)
                        val dismissedHash = Preferences.getString(
                            this@ComposeActivity,
                            Preferences.PREFERENCE_HOSTS_CHECK_DISMISSED_HASH,
                            ""
                        )
                        if (hostsCheck.readable && hostsCheck.hasRequiredBlocks && hostsCheck.fingerprint != dismissedHash) {
                            hostsCheckResult = hostsCheck
                        }
                    }
                }

                availableUpdate?.let { release ->
                    UpdateAvailableDialog(
                        releaseInfo = release,
                        onUpdate = {
                            availableUpdate = null
                            lifecycleScope.launch {
                                downloadHelper.enqueueSelfUpdate(release)
                            }
                        },
                        onDismiss = {
                            availableUpdate = null
                        }
                    )
                }

                // מציג את דיאלוג ה-Root רק אם אין כרגע דיאלוג עדכון שקופץ
                if (availableUpdate == null && showRootPrompt) {
                    RootRecommendationDialog(
                        isShizukuAvailable = isShizukuAvailable,
                        onEnableRoot = {
                            showRootPrompt = false
                            Preferences.putBoolean(this@ComposeActivity, Preferences.PREFERENCE_ROOT_INSTALLER_PROMPTED, true)
                            Preferences.putInteger(this@ComposeActivity, Preferences.PREFERENCE_INSTALLER_ID, Installer.ROOT.ordinal)
                            android.widget.Toast.makeText(this@ComposeActivity, "מצב התקנת Root הופעל בהצלחה", android.widget.Toast.LENGTH_SHORT).show()
                        },
                        onEnableShizuku = {
                            showRootPrompt = false
                            Preferences.putBoolean(this@ComposeActivity, Preferences.PREFERENCE_ROOT_INSTALLER_PROMPTED, true)
                            Preferences.putInteger(this@ComposeActivity, Preferences.PREFERENCE_INSTALLER_ID, Installer.SHIZUKU.ordinal)
                            android.widget.Toast.makeText(this@ComposeActivity, "מצב התקנת Shizuku הופעל בהצלחה", android.widget.Toast.LENGTH_SHORT).show()
                        },
                        onDismiss = {
                            showRootPrompt = false
                            Preferences.putBoolean(this@ComposeActivity, Preferences.PREFERENCE_ROOT_INSTALLER_PROMPTED, true)
                        }
                    )
                }

                // מציג אזהרת קובץ hosts רק אם אין דיאלוג עדכון או Root פתוח כרגע
                val activeHostsCheck = hostsCheckResult
                if (availableUpdate == null && !showRootPrompt && activeHostsCheck != null) {
                    HostsCheckDialog(
                        result = activeHostsCheck,
                        isManualCheck = false,
                        isFixing = isFixingHosts,
                        statusMessage = hostsStatusMessage,
                        onFixWithRoot = {
                            if (isFixingHosts) return@HostsCheckDialog
                            isFixingHosts = true
                            hostsStatusMessage = null
                            lifecycleScope.launch {
                                val fixRes = withContext(Dispatchers.IO) {
                                    HostsBlockerChecker.unblockHosts(this@ComposeActivity)
                                }
                                isFixingHosts = false
                                hostsStatusMessage = fixRes.message
                                fixRes.updatedCheck?.let { updated ->
                                    hostsCheckResult = updated
                                    if (updated.blockedEntries.isEmpty()) {
                                        Preferences.putString(
                                            this@ComposeActivity,
                                            Preferences.PREFERENCE_HOSTS_CHECK_DISMISSED_HASH,
                                            ""
                                        )
                                    }
                                }
                                android.widget.Toast.makeText(
                                    this@ComposeActivity,
                                    fixRes.message,
                                    android.widget.Toast.LENGTH_LONG
                                ).show()
                            }
                        },
                        onRecheck = {
                            lifecycleScope.launch {
                                val rechecked = withContext(Dispatchers.IO) {
                                    HostsBlockerChecker.checkHosts(this@ComposeActivity, forceCheckRoot = true)
                                }
                                hostsCheckResult = rechecked
                            }
                        },
                        onDismiss = {
                            if (activeHostsCheck.blockedEntries.isNotEmpty()) {
                                Preferences.putString(
                                    this@ComposeActivity,
                                    Preferences.PREFERENCE_HOSTS_CHECK_DISMISSED_HASH,
                                    activeHostsCheck.fingerprint
                                )
                            }
                            hostsCheckResult = null
                            hostsStatusMessage = null
                        }
                    )
                }

                // Keep FLAG_SECURE on until unlocked; auto-prompt while authenticating
                LaunchedEffect(lockState) {
                    when (lockState) {
                        LockState.AUTHENTICATING -> {
                            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                            promptUnlock(
                                onSuccess = { lockState = LockState.UNLOCKED },
                                onError = { lockState = LockState.LOCKED }
                            )
                        }

                        LockState.LOCKED -> window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                        LockState.UNLOCKED ->
                            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                }

                // Re-lock when returning from the background past the grace timeout
                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_STOP -> appLockManager.onBackgrounded()
                            Lifecycle.Event.ON_START ->
                                if (lockState == LockState.UNLOCKED &&
                                    appLockManager.shouldLock(this@ComposeActivity)
                                ) {
                                    lockState = LockState.AUTHENTICATING
                                }

                            else -> {}
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }

                when (lockState) {
                    LockState.UNLOCKED -> CompositionLocalProvider(
                        LocalUI provides localUI,
                        LocalNetworkStatus provides networkStatus
                    ) {
                        NavDisplay(startDestination = startDestination)
                    }

                    // Plain surface behind the prompt so dismissing it doesn't flash the lock card
                    LockState.AUTHENTICATING -> Surface(modifier = Modifier.fillMaxSize()) {}

                    LockState.LOCKED -> AppLockScreen(
                        onUnlock = { lockState = LockState.AUTHENTICATING }
                    )
                }
            }
        }
    }

    private fun promptUnlock(onSuccess: () -> Unit, onError: () -> Unit) {
        AppLockAuthenticator.authenticate(
            activity = this,
            title = getString(R.string.app_lock_prompt_title),
            subtitle = getString(R.string.app_lock_prompt_subtitle),
            onSuccess = {
                appLockManager.markUnlocked()
                onSuccess()
            },
            onError = { onError() }
        )
    }

    private fun resolveStartDestination(): Screen {
        if (!Preferences.getBoolean(this, Preferences.PREFERENCE_INTRO)) {
            return Screen.Onboarding
        }

        // 1. קריאת שם החבילה מדיפ-לינק או Intent חיצוני
        val targetPackage = intent.getPackageName()
        if (!targetPackage.isNullOrBlank()) {
            // ניתוב דרך Splash כדי להבטיח שסשן ההתחברות וה-Whitelist נטענו
            return Screen.Splash(packageName = targetPackage)
        }

        // 2. ניווט מבוסס Parcel (התראות / מסכים פנימיים)
        IntentCompat.getParcelableExtra(intent, Screen.PARCEL_KEY, Screen::class.java)?.let { screen ->
            if (screen is Screen.AppDetails) {
                return Screen.Splash(packageName = screen.packageName)
            }
            return screen
        }

        return defaultStart()
    }

    private fun defaultStart(): Screen = when {
        !Preferences.getBoolean(this, Preferences.PREFERENCE_INTRO) -> Screen.Onboarding
        else -> Screen.Splash()
    }

    private enum class LockState { AUTHENTICATING, LOCKED, UNLOCKED }
}
