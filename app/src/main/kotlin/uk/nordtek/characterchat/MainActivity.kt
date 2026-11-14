package uk.nordtek.characterchat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.withStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import uk.nordtek.characterchat.chat.ReplyNotifier
import uk.nordtek.characterchat.ui.VoiceReply
import uk.nordtek.characterchat.chat.ServiceTurnKeepAlive
import uk.nordtek.characterchat.chat.TurnKeepAliveController
import kotlinx.coroutines.flow.map
import uk.nordtek.characterchat.voice.AndroidVoicePartsFactory
import uk.nordtek.characterchat.voice.ChatVoicePort
import uk.nordtek.characterchat.voice.ServiceKeepAlive
import uk.nordtek.characterchat.voice.VoiceViewModel
import uk.nordtek.characterchat.ui.AppRoot
import uk.nordtek.characterchat.ui.ChatViewModel
import uk.nordtek.characterchat.ui.ChatViewModelFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val container get() = (application as CharacterChatApp).container

    private val chatViewModel: ChatViewModel by viewModels {
        ChatViewModelFactory(container.chatDeps(), java.time.Clock.systemDefaultZone())
    }

    private val voiceViewModel: VoiceViewModel by viewModels {
        object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                // Capture no Activity: this ViewModel outlives it across rotations.
                val settings = container.settings
                val parts = AndroidVoicePartsFactory(applicationContext, settings)
                val chat = chatViewModel
                return VoiceViewModel(
                    isEnabled = { settings.voiceModeEnabled.first() },
                    chat = ChatVoicePort(
                        isBusy = { chat.uiState.value.busy },
                        send = chat::send,
                        replies = chat.voiceReplies,
                    ),
                    partsFactory = parts::create,
                    keepAlive = ServiceKeepAlive(applicationContext),
                ) as T
            }
        }
    }

    private val replyNotifier by lazy { ReplyNotifier(applicationContext) }
    private var turnKeepAlive: TurnKeepAliveController? = null
    private var launchGeneration = 0
    private var askedByHand = false // the pending mic permission request came from the mic button

    private var askedNotifications = false
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    /** Typed chats never ask for the microphone, so the reply notice needs its own one-time ask (Android 13+). */
    private fun askNotificationsOnce() {
        if (askedNotifications || android.os.Build.VERSION.SDK_INT < 33) return
        askedNotifications = true
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private val micPermission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        val granted = result[Manifest.permission.RECORD_AUDIO] ?: hasMicPermission()
        if (granted) { if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) voiceViewModel.begin(ignoreSetting = askedByHand) }
        else Toast.makeText(this, R.string.voice_no_permission, Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val voiceActive by voiceViewModel.active.collectAsStateWithLifecycle()
            AppRoot(container, chatViewModel, voiceActive = voiceActive, onVoiceToggle = ::toggleVoiceByHand)
        }
        turnKeepAlive = TurnKeepAliveController(
            lifecycleScope, chatViewModel.uiState.map { it.working }, voiceViewModel.active, ServiceTurnKeepAlive(applicationContext),
        )
        lifecycleScope.launch {
            chatViewModel.uiState.map { it.busy }.distinctUntilChanged().collect { busy ->
                if (busy && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) askNotificationsOnce()
            }
        }
        // A reply to a conversation that was left meanwhile: its screen is not shown, so it is announced like one out of sight.
        lifecycleScope.launch {
            chatViewModel.backgroundReplies.collect { reply ->
                when (reply) {
                    is VoiceReply.Reply -> if (reply.text.isNotBlank()) replyNotifier.replyArrived(reply.text)
                    VoiceReply.Failed -> replyNotifier.replyFailed()
                }
            }
        }
        // Not repeatOnLifecycle: a reply that lands while the app is out of sight is exactly the case to announce.
        lifecycleScope.launch {
            chatViewModel.voiceReplies.collect { reply ->
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) || voiceViewModel.active.value) return@collect
                when (reply) {
                    is VoiceReply.Reply -> if (reply.text.isNotBlank()) replyNotifier.replyArrived(reply.text)
                    VoiceReply.Failed -> replyNotifier.replyFailed()
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                voiceViewModel.notice.collect { Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show() }
            }
        }
        if (savedInstanceState == null) {
            handleOAuthRedirect(intent)
            startVoiceModeIfRequested(intent)
        }
    }

    override fun onStart() {
        super.onStart()
        replyNotifier.cancel() // the user is looking at the chat now
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleOAuthRedirect(intent)
        startVoiceModeIfRequested(intent)
    }

    override fun onDestroy() {
        // Leaving for good (not a rotation): the turn dies with the view model, so its service must not linger.
        if (isFinishing) turnKeepAlive?.release()
        super.onDestroy()
    }

    /** A running session continues in the background (the foreground service keeps it alive); only a launch still waiting is void. */
    override fun onStop() {
        super.onStop()
        launchGeneration++
    }

    private fun hasMicPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** The first ask also requests the notification permission (Android 13+) so the "voice chat running" notice shows. */
    private fun requestMicPermission() {
        val wanted = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (android.os.Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }
        micPermission.launch(wanted.toTypedArray())
    }

    /** A fresh launch from the launcher or the assistant ("open the app") starts voice mode when the setting is on. */
    private fun startVoiceModeIfRequested(intent: Intent?) {
        if (intent?.action != Intent.ACTION_MAIN) return
        val generation = ++launchGeneration
        lifecycleScope.launch {
            lifecycle.withStarted { }
            if (!container.settings.voiceModeEnabled.first() || generation != launchGeneration) return@launch
            if (hasMicPermission()) voiceViewModel.begin() else { askedByHand = false; requestMicPermission() }
        }
    }

    /** The mic button: stops a running session, otherwise starts one whatever the start-up switch says. */
    private fun toggleVoiceByHand() {
        if (voiceViewModel.active.value) { voiceViewModel.end(); return }
        if (hasMicPermission()) voiceViewModel.begin(ignoreSetting = true)
        else { askedByHand = true; requestMicPermission() }
    }

    /**
     * Forwards an MCP OAuth redirect to the app container, which completes it in the application scope (a rotation
     * mid-exchange does not lose the login). Only fixed/sanitized messages are shown; the Toast uses the application
     * context so no Activity is retained.
     */
    private fun handleOAuthRedirect(intent: Intent?) {
        val uri = intent?.data ?: return
        if (intent.action != Intent.ACTION_VIEW || uri.scheme != "uk.nordtek.characterchat" || uri.host != "oauth") return
        setIntent(Intent(intent).setData(null)) // don't process the same redirect twice
        val container = (application as CharacterChatApp).container
        val result = container.completeOAuth(uri)
        val appContext = applicationContext
        container.appScope.launch(Dispatchers.Main) {
            Toast.makeText(appContext, result.await(), Toast.LENGTH_LONG).show()
        }
    }
}
