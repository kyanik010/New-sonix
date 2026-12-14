package com.liquidtv.app

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.liquidtv.app.domain.repository.TrialAccessManager
import com.liquidtv.app.domain.repository.UserPreferencesRepository
import com.liquidtv.app.player.LiquidTVPlaybackService
import com.liquidtv.app.ui.LiquidTVApp
import com.liquidtv.app.ui.theme.AppThemeCatalog
import com.liquidtv.app.ui.theme.LiquidTVTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var userPreferencesRepository: UserPreferencesRepository

    @Inject
    lateinit var trialAccessManager: TrialAccessManager

    private var hasStoppedInBackground = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Full-screen immersive for TV
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val insetsController = WindowInsetsControllerCompat(window, window.decorView)
        insetsController.hide(WindowInsetsCompat.Type.systemBars())
        insetsController.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE

        lifecycleScope.launch {
            trialAccessManager.refreshTrialStatus()
        }
        lifecycleScope.launch {
            trialAccessManager.trialState.collectLatest { state ->
                if (state.isExpired) {
                    runCatching {
                        stopService(Intent(this@MainActivity, LiquidTVPlaybackService::class.java))
                    }
                }
            }
        }

        setContent {
            val activeThemeId by userPreferencesRepository.getAppTheme()
                .collectAsStateWithLifecycle(initialValue = AppThemeCatalog.DEFAULT_THEME_ID)
            val activeTheme = remember(activeThemeId) {
                AppThemeCatalog.resolve(activeThemeId)
            }

            LaunchedEffect(activeTheme.isLight) {
                insetsController.isAppearanceLightStatusBars = activeTheme.isLight
                insetsController.isAppearanceLightNavigationBars = activeTheme.isLight
            }

            LiquidTVTheme(theme = activeTheme) {
                LiquidTVApp()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (hasStoppedInBackground) {
            hasStoppedInBackground = false
        }
        lifecycleScope.launch {
            trialAccessManager.refreshTrialStatus()
        }
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations) {
            hasStoppedInBackground = true
        }
    }
}
