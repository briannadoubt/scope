package com.briannadoubt.scope

import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewModelScope
import com.briannadoubt.scope.local.LocalBoards
import com.briannadoubt.scope.net.KeystoreIdentityStore
import com.briannadoubt.scope.net.Pairing
import com.briannadoubt.scope.net.networkAvailable
import com.briannadoubt.scope.store.AppStore
import com.briannadoubt.scope.store.BoardCache
import com.briannadoubt.scope.store.ConnectionStore
import com.briannadoubt.scope.store.KeystoreSecretStore
import com.briannadoubt.scope.store.PreferenceValues
import com.briannadoubt.scope.ui.ScopeRoot
import com.briannadoubt.scope.ui.ScopeTheme
import kotlinx.coroutines.launch

/** Keeps the store alive while the device rotates, folds or resizes. */
class ScopeViewModel(application: Application) : AndroidViewModel(application) {
    private val context: Application = getApplication()
    private fun values(name: String) = PreferenceValues(context.getSharedPreferences(name, Context.MODE_PRIVATE))
    private val identities = KeystoreIdentityStore()

    val preferences = values("view")
    val pairing = Pairing(identities)
    val store = AppStore(
        connections = ConnectionStore(values("connection"), KeystoreSecretStore(values("secrets"))),
        cache = BoardCache(context.noBackupFilesDir.resolve("boards")),
        identities = identities,
        localBoards = LocalBoards(context.filesDir.resolve("boards"), locked = context.noBackupFilesDir.resolve("locked")),
        settings = preferences,
        background = viewModelScope,
    )

    init {
        viewModelScope.launch { store.restore() }
    }
}

class MainActivity : ComponentActivity() {
    private val model: ScopeViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        lifecycleScope.launch {
            // Live updates run only while the app is on screen. Coming back reloads the board.
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { networkAvailable(this@MainActivity).collect { model.store.hasNetwork = it } }
                launch { model.store.live() }
            }
        }
        setContent {
            ScopeTheme { ScopeRoot(model.store, model.pairing, model.preferences) }
        }
    }
}
