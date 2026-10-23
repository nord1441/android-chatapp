package uk.nordtek.characterchat

import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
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

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent { AppRoot(container, chatViewModel) }
        if (savedInstanceState == null) handleOAuthRedirect(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleOAuthRedirect(intent)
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
