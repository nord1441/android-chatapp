package uk.nordtek.characterchat.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.flow.Flow
import uk.nordtek.characterchat.R
import uk.nordtek.characterchat.avatar.AvatarPort
import uk.nordtek.characterchat.avatar.AvatarView
import uk.nordtek.characterchat.avatar.LoadErrorCode
import uk.nordtek.characterchat.background.BackgroundType
import uk.nordtek.characterchat.character.Character
import uk.nordtek.characterchat.data.BackgroundSetting

/** Delegates the VM's [AvatarPort]/[AvatarHost] to one [AvatarView]; dropped (and the view with it) on detach. */
internal class AvatarAdapter(private val view: AvatarView) : AvatarPort, AvatarHost {
    override fun setMorph(name: String, weight: Float, fade: Float) = view.setMorph(name, weight, fade)
    override fun clearMorphs(fade: Float) = view.clearMorphs(fade)
    override fun playAction(vmd: String, fade: Float) = view.playAction(vmd, fade)

    override fun applyCharacter(c: Character) {
        view.setCharacterAssets(c.modelPmx, c.idleVmds)
        val t = c.transform
        view.setTransform(t.x, t.y, t.scale, t.rotYDeg)
    }
}

/** Maps avatar load codes to the notice shown to the user; null = nothing to show. */
internal fun loadNoticeRes(model: Int, motion: Int): Int? = when {
    model <= LoadErrorCode.EGL_INIT_FAILED -> R.string.avatar_renderer_failed
    !LoadErrorCode.isOk(model) -> R.string.avatar_model_failed
    motion < 0 -> R.string.avatar_motion_failed
    else -> null
}

/**
 * The full-screen avatar. One [AvatarView] per composition: attached to the ViewModel while composed and detached
 * on dispose (rotation creates a new view; [ChatViewModel.attachAvatar] re-applies the current character). The
 * current emotion is not exposed by the ViewModel, so a view recreated mid-reply shows the idle pose until the next
 * emotion arrives.
 */
@Composable
fun AvatarLayer(
    viewModel: ChatViewModel,
    background: Flow<BackgroundSetting?>,
    onNoticeRes: (Int?) -> Unit,
    modifier: Modifier = Modifier,
    /** Horizontal offset added to the character's own position (wide screens move it to the left pane). */
    shiftX: Float = 0f,
) {
    val context = LocalContext.current
    val view = remember(context) { AvatarView(context) }
    val lifecycleOwner = LocalLifecycleOwner.current
    val notice by rememberUpdatedState(onNoticeRes)

    DisposableEffect(view, viewModel) {
        view.onLoadResult = { model, motion -> notice(loadNoticeRes(model, motion)) }
        val adapter = AvatarAdapter(view)
        viewModel.attachAvatar(adapter, adapter)
        onDispose {
            viewModel.detachAvatar()
            view.onLoadResult = null
        }
    }
    DisposableEffect(view, lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> view.onHostStart()
                Lifecycle.Event.ON_STOP -> view.onHostStop()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    SideEffect { view.setShiftX(shiftX) }
    LaunchedEffect(view, background) {
        background.collect { b -> view.setBackground(b?.path, b?.type ?: BackgroundType.IMAGE) }
    }
    AndroidView(factory = { view }, modifier = modifier)
}
