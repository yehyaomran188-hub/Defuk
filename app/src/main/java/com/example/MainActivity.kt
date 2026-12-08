package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.lifecycle.ViewModelProvider.AndroidViewModelFactory.Companion.APPLICATION_KEY
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.example.audio.VoiceSpeaker
import com.example.audio.WavAudioRecorder
import com.example.auth.authStateFlow
import com.example.data.ai.DifekAiService
import com.example.data.repository.ChatRepository
import com.example.firebase.configureAppCheck
import com.example.ui.screens.AuthScreen
import com.example.ui.screens.ChatScreen
import com.example.ui.screens.LiveVoiceScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.DifekTheme
import com.example.ui.viewmodel.DifekChatViewModel
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.FirebaseFirestore

const val ROUTE_CHAT = "chat"
const val ROUTE_LIVE_VOICE = "live_voice"
const val ROUTE_SETTINGS = "settings"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // STEP 1: Configure App Check with launch intent before UI, ViewModels, or Firebase calls
        configureAppCheck(this, intent)

        enableEdgeToEdge()
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                DifekTheme(darkTheme = true) {
                    AppNavigation()
                }
            }
        }
    }
}

@Composable
fun AppNavigation() {
    val auth = Firebase.auth
    val currentUser by auth.authStateFlow()
        .collectAsStateWithLifecycle(initialValue = auth.currentUser)

    val user = currentUser
    if (user == null) {
        AuthScreen(onAuthSuccess = {})
    } else {
        val uid = user.uid
        val displayName = user.displayName.orEmpty()
        val email = user.email.orEmpty()

        key(uid) {
            val chatViewModel: DifekChatViewModel = viewModel(
                key = uid,
                factory = viewModelFactory {
                    initializer {
                        val app = checkNotNull(this[APPLICATION_KEY]) {
                            "APPLICATION_KEY missing from CreationExtras"
                        }
                        val databaseId = app.getString(R.string.firestore_database_id)
                        val db = FirebaseFirestore.getInstance(databaseId)
                        DifekChatViewModel(
                            repository = ChatRepository(db = db, auth = auth),
                            aiService = DifekAiService(),
                            audioRecorder = WavAudioRecorder(),
                            voiceSpeaker = VoiceSpeaker(app),
                            currentUserId = uid,
                            userDisplayName = displayName,
                            userEmail = email
                        )
                    }
                }
            )

            val navController = rememberNavController()
            NavHost(
                navController = navController,
                startDestination = ROUTE_CHAT
            ) {
                composable(ROUTE_CHAT) {
                    ChatScreen(
                        viewModel = chatViewModel,
                        onOpenLiveVoice = { navController.navigate(ROUTE_LIVE_VOICE) },
                        onOpenSettings = { navController.navigate(ROUTE_SETTINGS) }
                    )
                }
                composable(ROUTE_LIVE_VOICE) {
                    LiveVoiceScreen(
                        viewModel = chatViewModel,
                        onBack = { navController.popBackStack() },
                        onOpenSettings = { navController.navigate(ROUTE_SETTINGS) }
                    )
                }
                composable(ROUTE_SETTINGS) {
                    SettingsScreen(
                        viewModel = chatViewModel,
                        onBack = { navController.popBackStack() }
                    )
                }
            }
        }
    }
}
