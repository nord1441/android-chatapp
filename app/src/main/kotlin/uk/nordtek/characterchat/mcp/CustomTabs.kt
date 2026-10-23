package uk.nordtek.characterchat.mcp

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.browser.customtabs.CustomTabsIntent

/** Opens [uri] (e.g. from [McpOAuth.beginAuthorization]) in a Custom Tab, or the default browser if none. */
fun openCustomTab(context: Context, uri: Uri) {
    val intent = CustomTabsIntent.Builder().build()
    if (context !is android.app.Activity) intent.intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    intent.launchUrl(context, uri)
}
