package ru.local.shmel_tv

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

enum class Screen { Main, Settings, Profiles }

class MainActivity : ComponentActivity() {
    private val screenState = mutableStateOf(Screen.Main)
    private val settingsProfileName = mutableStateOf<String?>(null)
    private val settingsInitialTab = mutableStateOf(0)
    private val vpnPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startVpnService(this)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = true
            isAppearanceLightNavigationBars = true
        }
        lifecycleScope.launch {
            InstalledAppsCache.preload(applicationContext)
        }
        setContent {
            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = Color.Transparent
                ) {
                    AppScreen(this, screenState, settingsProfileName, settingsInitialTab)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        TunnelState.isAppVisible.value = true
    }

    override fun onStop() {
        TunnelState.isAppVisible.value = false
        super.onStop()
    }

    fun requestVpnPermission(intent: Intent) {
        vpnPermissionLauncher.launch(intent)
    }

}

@Composable
fun AppScreen(
    activity: MainActivity,
    screenState: MutableState<Screen>,
    settingsProfileName: MutableState<String?>,
    settingsInitialTab: MutableState<Int>
) {
    var screen by screenState
    Box(modifier = Modifier.fillMaxSize()) {
        Image(
            painter = painterResource(R.drawable.app_background),
            contentDescription = null,
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop
        )
        if (screen == Screen.Main) {
            MainScreen(
                onOpenSettings = { screen = Screen.Profiles },
                activity = activity
            )
        } else if (screen == Screen.Settings) {
            SettingsScreen(
                onSaved = { screen = Screen.Main },
                onBack = { screen = Screen.Profiles },
                initialProfileName = settingsProfileName.value,
                initialSettingsTab = settingsInitialTab.value
            )
        } else {
            ProfilesScreen(
                onBack = { screen = Screen.Main },
                onOpenSettings = { profileName ->
                    settingsProfileName.value = profileName
                    settingsInitialTab.value = 0
                    screen = Screen.Settings
                }
            )
        }
    }
}
