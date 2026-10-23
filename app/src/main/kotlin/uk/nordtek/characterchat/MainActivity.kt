package uk.nordtek.characterchat

import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.Text
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.mcp.McpOAuth
import uk.nordtek.characterchat.mcp.McpOAuthException

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { Text("hello") }
        if (savedInstanceState == null) handleOAuthRedirect(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleOAuthRedirect(intent)
    }

    /** Forwards an MCP OAuth redirect to [McpOAuth]. Only fixed/sanitized messages are shown or logged. */
    private fun handleOAuthRedirect(intent: Intent?) {
        val uri = intent?.data ?: return
        if (intent.action != Intent.ACTION_VIEW || uri.scheme != "uk.nordtek.characterchat" || uri.host != "oauth") return
        setIntent(Intent(intent).setData(null)) // don't process the same redirect twice
        val oauth = McpOAuth.shared(applicationContext)
        lifecycleScope.launch {
            val message = try {
                oauth.completeAuthorization(uri)
                "ログインしました"
            } catch (e: CancellationException) {
                throw e
            } catch (e: McpOAuthException) {
                e.message ?: "ログインに失敗しました"
            } catch (e: Exception) {
                Log.w(TAG, "OAuth completion failed: ${e.javaClass.simpleName}")
                "ログインに失敗しました"
            }
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
        }
    }

    private companion object {
        const val TAG = "MainActivity"
    }
}
