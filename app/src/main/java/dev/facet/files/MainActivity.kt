package dev.facet.files

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.facet.files.ops.OperationCenter
import dev.facet.files.ui.Appearance
import dev.facet.files.ui.FacetApp
import dev.facet.files.ui.FacetTheme
import dev.facet.files.ui.LocalAppearance
import dev.facet.files.ui.PermissionScreen

class MainActivity : ComponentActivity() {
    private val model: FilesViewModel by viewModels()
    private var granted by mutableStateOf(false)

    private val legacyRequest =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            granted = hasAccess()
            // Android stops showing the prompt after repeated denial.
            if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()))
            }
        }

    private val notificationRequest =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    /** Asked when first needed. Work continues either way; only the notification is hidden. */
    private fun askToNotify() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationRequest.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Load persisted operations before Compose reads the queue, even if the
        // foreground service has not yet been started in this process.
        OperationCenter.init(applicationContext)
        enableEdgeToEdge()
        setContent {
            val dark = when (model.themeMode) {
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
                ThemeMode.LIGHT -> false
                ThemeMode.DARK -> true
            }
            // The status and navigation bar icons must follow the app's theme, not the phone's.
            LaunchedEffect(dark) {
                val bars = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { dark }
                enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
            }
            val working = OperationCenter.operations.any { it.active }
            LaunchedEffect(working) { if (working) askToNotify() }
            val appearance = Appearance(
                folderColor = model.folderColor?.let { androidx.compose.ui.graphics.Color(it) },
                iconScale = model.iconScale,
                haptics = model.hapticsEnabled,
            )
            CompositionLocalProvider(LocalAppearance provides appearance) {
                FacetTheme(dark) {
                    if (granted) FacetApp(model) else PermissionScreen(::requestAccess)
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        granted = hasAccess()
        // Other apps may have changed files while we were away.
        if (granted) model.refresh()
    }

    private fun hasAccess(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        }

    private fun packageUri(): Uri = Uri.fromParts("package", packageName, null)

    private fun requestAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri()))
            } catch (e: android.content.ActivityNotFoundException) {
                startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
            }
        } else {
            legacyRequest.launch(
                arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE),
            )
        }
    }
}
