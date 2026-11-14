package uk.nordtek.characterchat.debug

import android.net.Uri
import android.os.Bundle
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import uk.nordtek.characterchat.avatar.AvatarView
import uk.nordtek.characterchat.background.BackgroundType
import uk.nordtek.characterchat.importer.AssetImporter
import uk.nordtek.characterchat.importer.DocumentFileNode
import kotlin.concurrent.thread

/**
 * DEBUG BUILDS ONLY. Minimal harness for manually exercising [AvatarView]:
 * pick a PMX folder / idle VMDs / an action VMD / a background, then drive
 * setMorph / clearMorphs / playAction. Not part of release builds (src/debug).
 */
class AvatarDebugActivity : ComponentActivity() {

    // Process-wide so picks survive rotation (activity recreation).
    private object Picks {
        var pmx: String? = null
        var idle: List<String> = emptyList()
        var action: String? = null
        var bg: String? = null
        var bgType = BackgroundType.IMAGE
    }

    private lateinit var avatar: AvatarView
    private lateinit var status: TextView
    private val importer by lazy { AssetImporter(this) }

    private val pickModel = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        uri ?: return@registerForActivityResult
        background("import model") {
            val doc = DocumentFile.fromTreeUri(this, uri) ?: error("bad tree uri")
            Picks.pmx = importer.importModelTree(DocumentFileNode(doc, this), "debug_model")
            "model: ${Picks.pmx}"
        }
    }
    private val pickIdle = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        background("import idle VMDs") {
            Picks.idle = uris.mapIndexed { i, u -> importer.importFile(u, "debug_motions", "idle$i.vmd") }
            "idle VMDs: ${Picks.idle.size}"
        }
    }
    private val pickAction = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri ?: return@registerForActivityResult
        background("import action VMD") {
            Picks.action = importer.importFile(uri, "debug_motions", "action.vmd")
            "action: ${Picks.action}"
        }
    }
    private val pickBg = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri ?: return@registerForActivityResult
        background("import background") {
            Picks.bgType = BackgroundType.fromMimeType(contentResolver.getType(uri))
            Picks.bg = importer.importFile(uri, "debug_bg", "bg")
            "background (${Picks.bgType}): ${Picks.bg}"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        avatar = AvatarView(this)
        status = TextView(this).apply { text = "ready" }
        avatar.onLoadResult = { m, mo -> status.text = "onLoadResult model=$m motion=$mo" }
        // Restore previous picks after rotation.
        avatar.setBackground(Picks.bg, Picks.bgType)
        avatar.setCharacterAssets(Picks.pmx, Picks.idle)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0x88000000.toInt())
            addView(status)
            fun row(vararg b: Pair<String, () -> Unit>) = addView(LinearLayout(context).apply {
                b.forEach { (t, f) -> addView(Button(context).apply { text = t; setOnClickListener { f() } }) }
            })
            row("PMX folder" to { pickModel.launch(null) },
                "Idle VMDs" to { pickIdle.launch(arrayOf("*/*")) },
                "Action VMD" to { pickAction.launch(arrayOf("*/*")) },
                "Background" to { pickBg.launch(arrayOf("image/*", "video/*")) })
            row("Apply" to { applyAssets() },
                "Missing PMX" to { avatar.setCharacterAssets("/nonexistent/missing.pmx", emptyList()) },
                "Morph on" to { avatar.setMorph("笑い", 1f, 0.3f) },
                "Clear" to { avatar.clearMorphs(0.3f) },
                "Play action" to { Picks.action?.let { avatar.playAction(it, 0.3f) } },
                "Snapshot" to { snapshot() })
        }
        setContentView(FrameLayout(this).apply {
            addView(avatar, FrameLayout.LayoutParams(-1, -1))
            addView(panel, FrameLayout.LayoutParams(-2, -2))
        })
        if (intent.getBooleanExtra("snapshot", false)) snapshot()
    }

    /** Card picture check: renders the first stored character with a model offscreen (no background) into snapshot.png. */
    private fun snapshot() {
        lifecycleScope.launch {
            val container = (application as uk.nordtek.characterchat.CharacterChatApp).container
            val c = container.characters.observeAll().first().firstOrNull { it.modelPmx != null }
            if (c == null) { status.text = "snapshot: no character with a model"; return@launch }
            val bmp = uk.nordtek.characterchat.avatar.AvatarSnapshot().capture(
                c.modelPmx, c.idleVmds, c.transform.x, c.transform.y, c.transform.scale, c.transform.rotYDeg,
            )
            if (bmp == null) { status.text = "snapshot: failed"; return@launch }
            val f = java.io.File(getExternalFilesDir(null), "snapshot.png")
            f.outputStream().use { bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
            status.text = "snapshot: ${f.path} ${bmp.width}x${bmp.height}"
        }
    }

    private fun applyAssets() {
        avatar.setBackground(Picks.bg, Picks.bgType)
        avatar.setCharacterAssets(Picks.pmx, Picks.idle)
    }

    override fun onStart() { super.onStart(); avatar.onHostStart() }
    override fun onStop() { avatar.onHostStop(); super.onStop() }

    private fun background(what: String, work: () -> String) {
        thread {
            val msg = try { work() } catch (e: Exception) { "$what failed: $e" }
            runOnUiThread { status.text = msg; Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
        }
    }
}
