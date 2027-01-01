package screen.party.game.local

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.lifecycle.ViewModelProvider
import screen.party.game.local.core.AppContainer
import screen.party.game.local.ui.MesclaViewModel
import screen.party.game.local.ui.navigation.MesclaApp

class MainActivity : ComponentActivity() {
    private lateinit var appContainer: AppContainer

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        appContainer = AppContainer.getInstance(applicationContext)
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
            AppContainer.releaseInstance()
        }
    }
}
