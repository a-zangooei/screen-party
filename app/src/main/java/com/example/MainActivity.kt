package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import com.example.core.AppContainer
import com.example.ui.MesclaViewModel
import com.example.ui.navigation.MesclaApp

class MainActivity : ComponentActivity() {
    private lateinit var appContainer: AppContainer

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        appContainer = AppContainer(applicationContext)
        val viewModel = ViewModelProvider(
            this,
            MesclaViewModel.Factory(appContainer)
        )[MesclaViewModel::class.java]

        setContent {
            MesclaApp(viewModel = viewModel)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) {
            appContainer.discoveryManager.stopAdvertising()
            appContainer.discoveryManager.stopBrowsing()
            appContainer.feedbackManager.release()
        }
    }
}
