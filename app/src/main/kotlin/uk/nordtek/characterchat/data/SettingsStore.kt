package uk.nordtek.characterchat.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.io.IOException
import uk.nordtek.characterchat.background.BackgroundType

enum class Provider { OPENAI, SAKANA, ANTHROPIC, GEMINI, FASTMETAL }

data class LlmSelection(val provider: Provider, val model: String)

data class BackgroundSetting(val path: String, val type: BackgroundType)

/** A corrupt settings file is replaced by empty defaults. Shared by production and tests. */
internal val settingsCorruptionHandler = ReplaceFileCorruptionHandler<Preferences> { emptyPreferences() }

private val Context.settingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "settings",
    corruptionHandler = settingsCorruptionHandler,
)

/** Allowed range of the spoken voice's pitch and speed (1 = the engine's normal voice). */
object VoiceRange {
    const val MIN = 0.5f
    const val MAX = 2f
    fun clamp(v: Float): Float = if (v.isNaN()) 1f else v.coerceIn(MIN, MAX)
}

/** The speech engine (package name) and voice name used to read replies; null = the device default. */
data class VoiceChoice(val engine: String? = null, val voice: String? = null)

/** A delayed reply the app is still waiting out: the answer to [sessionId]'s newest user messages is due at [deadlineEpochMs]. */
data class PendingReply(val sessionId: Long, val deadlineEpochMs: Long)

/** How see-through the chat history's bubbles are (0 = solid, [MAX] = nearly invisible). */
object HistoryTransparency {
    const val DEFAULT = 0.1f
    const val MAX = 0.9f
    fun clamp(v: Float): Float = if (v.isNaN()) DEFAULT else v.coerceIn(0f, MAX)
}

/** Allowed range (minutes) of the idle time before the character speaks first. */
object ProactiveIdle {
    const val MIN = 30
    const val MAX = 1440
    const val DEFAULT = 180
    fun clamp(v: Int): Int = v.coerceIn(MIN, MAX)
}

class SettingsStore(private val ds: DataStore<Preferences>) {
    private val data: Flow<Preferences> = ds.data.catch { if (it is IOException) emit(emptyPreferences()) else throw it }

    constructor(context: Context) : this(context.applicationContext.settingsDataStore)

    val llmSelection: Flow<LlmSelection?> = data.map { p ->
        val provider = p[PROVIDER]?.let { n -> Provider.values().firstOrNull { it.name == n } }
        val model = p[MODEL]
        if (provider != null && model != null) LlmSelection(provider, model) else null
    }

    suspend fun setLlmSelection(s: LlmSelection) {
        ds.edit {
            it[PROVIDER] = s.provider.name; it[MODEL] = s.model
            it[providerModelKey(s.provider)] = s.model // remembered for the chat's LLM switcher
        }
    }

    /** The last model selected for each provider (only providers that were ever selected). */
    val llmModels: Flow<Map<Provider, String>> = data.map { p ->
        Provider.values().mapNotNull { pr -> p[providerModelKey(pr)]?.let { pr to it } }.toMap()
    }

    val notionDatabaseId: Flow<String?> = data.map { it[NOTION_DB] }

    suspend fun setNotionDatabaseId(id: String?) {
        ds.edit { if (id == null) it.remove(NOTION_DB) else it[NOTION_DB] = id }
    }

    /** Notion chat backup on/off. Missing, corrupt or wrongly typed = false. */
    val backupEnabled: Flow<Boolean> = data.map { p -> try { p[BACKUP_ENABLED] ?: false } catch (_: ClassCastException) { false } }

    suspend fun setBackupEnabled(on: Boolean) {
        ds.edit { it[BACKUP_ENABLED] = on }
    }

    /** Auto-import of other devices' conversations (needs the backup on). Missing, corrupt or wrongly typed = true. */
    val backupPullEnabled: Flow<Boolean> = data.map { p -> try { p[BACKUP_PULL_ENABLED] ?: true } catch (_: ClassCastException) { true } }

    suspend fun setBackupPullEnabled(on: Boolean) {
        ds.edit { it[BACKUP_PULL_ENABLED] = on }
    }

    /** The backup database (never the memory database); null = none chosen. */
    val backupDatabaseId: Flow<String?> = data.map { p -> try { p[BACKUP_DB] } catch (_: ClassCastException) { null } }

    suspend fun setBackupDatabaseId(id: String?) {
        ds.edit { if (id == null) it.remove(BACKUP_DB) else it[BACKUP_DB] = id }
    }

    /** Only sessions started at/after this epoch millis are backed up (0 = everything, also the past). */
    val backupNotBefore: Flow<Long> = data.map { p -> try { p[BACKUP_NOT_BEFORE] ?: 0L } catch (_: ClassCastException) { 0L } }

    suspend fun setBackupNotBefore(epochMillis: Long) {
        ds.edit { it[BACKUP_NOT_BEFORE] = epochMillis }
    }

    /** Cached schema of the dedicated Notion database (JSON owned by memory.SettingsDatabaseInfoStore). */
    suspend fun notionDatabaseInfoJson(): String? = data.first()[NOTION_DB_INFO]

    suspend fun setNotionDatabaseInfoJson(json: String?) {
        ds.edit { if (json == null) it.remove(NOTION_DB_INFO) else it[NOTION_DB_INFO] = json }
    }

    /** The character shown in the chat (null = none chosen yet: the UI falls back to the first character). */
    val selectedCharacterId: Flow<Long?> = data.map { it[SELECTED_CHARACTER] }

    suspend fun setSelectedCharacterId(id: Long?) {
        ds.edit { if (id == null) it.remove(SELECTED_CHARACTER) else it[SELECTED_CHARACTER] = id }
    }

    val background: Flow<BackgroundSetting?> = data.map { p ->
        p[BG_PATH]?.let { path ->
            val type = p[BG_TYPE]?.let { n -> BackgroundType.values().firstOrNull { it.name == n } } ?: BackgroundType.IMAGE
            BackgroundSetting(path, type)
        }
    }

    suspend fun setBackground(b: BackgroundSetting?) {
        ds.edit {
            if (b == null) { it.remove(BG_PATH); it.remove(BG_TYPE) }
            else { it[BG_PATH] = b.path; it[BG_TYPE] = b.type.name }
        }
    }

    /** First-run checklist finished (or postponed after consent). Missing, corrupt or wrongly typed = false. */
    val onboardingDone: Flow<Boolean> = data.map { p -> try { p[ONBOARDING_DONE] ?: false } catch (_: ClassCastException) { false } }

    suspend fun setOnboardingDone(done: Boolean) {
        ds.edit { it[ONBOARDING_DONE] = done }
    }

    /** Epoch millis when the one-time data notice was accepted; null = not accepted (or unreadable). */
    val consentAcceptedAt: Flow<Long?> = data.map { p -> try { p[CONSENT_AT] } catch (_: ClassCastException) { null } }

    suspend fun setConsentAcceptedAt(epochMillis: Long) {
        ds.edit { it[CONSENT_AT] = epochMillis }
    }

    /** Voice conversation mode on app start. Missing, corrupt or wrongly typed = false. */
    val voiceModeEnabled: Flow<Boolean> = data.map { p -> try { p[VOICE_MODE] ?: false } catch (_: ClassCastException) { false } }

    suspend fun setVoiceModeEnabled(enabled: Boolean) {
        ds.edit { it[VOICE_MODE] = enabled }
    }

    val voicePitch: Flow<Float> = data.map { p -> try { VoiceRange.clamp(p[VOICE_PITCH] ?: 1f) } catch (_: ClassCastException) { 1f } }
    val voiceRate: Flow<Float> = data.map { p -> try { VoiceRange.clamp(p[VOICE_RATE] ?: 1f) } catch (_: ClassCastException) { 1f } }

    suspend fun setVoicePitch(v: Float) { ds.edit { it[VOICE_PITCH] = VoiceRange.clamp(v) } }
    suspend fun setVoiceRate(v: Float) { ds.edit { it[VOICE_RATE] = VoiceRange.clamp(v) } }

    val voiceChoice: Flow<VoiceChoice> = data.map { p ->
        VoiceChoice(
            engine = try { p[VOICE_ENGINE] } catch (_: ClassCastException) { null },
            voice = try { p[VOICE_NAME] } catch (_: ClassCastException) { null },
        )
    }

    suspend fun setVoiceChoice(choice: VoiceChoice) {
        ds.edit { p ->
            if (choice.engine == null) p.remove(VOICE_ENGINE) else p[VOICE_ENGINE] = choice.engine
            if (choice.voice == null) p.remove(VOICE_NAME) else p[VOICE_NAME] = choice.voice
        }
    }

    val historyTransparency: Flow<Float> = data.map { p ->
        try { HistoryTransparency.clamp(p[HISTORY_TRANSPARENCY] ?: HistoryTransparency.DEFAULT) } catch (_: ClassCastException) { HistoryTransparency.DEFAULT }
    }

    suspend fun setHistoryTransparency(v: Float) { ds.edit { it[HISTORY_TRANSPARENCY] = HistoryTransparency.clamp(v) } }

    /** Answer after a random 0-15 minute delay, like a person would. Missing, corrupt or wrongly typed = false. */
    val delayedReplyEnabled: Flow<Boolean> = data.map { p -> try { p[DELAYED_REPLY] ?: false } catch (_: ClassCastException) { false } }

    suspend fun setDelayedReplyEnabled(enabled: Boolean) {
        ds.edit { it[DELAYED_REPLY] = enabled }
    }

    /** The character speaks first after a quiet while. Missing, corrupt or wrongly typed = false. */
    val proactiveEnabled: Flow<Boolean> = data.map { p -> try { p[PROACTIVE_ENABLED] ?: false } catch (_: ClassCastException) { false } }

    suspend fun setProactiveEnabled(on: Boolean) { ds.edit { it[PROACTIVE_ENABLED] = on } }

    /** Minutes without activity before the character speaks first. */
    val proactiveIdleMinutes: Flow<Int> = data.map { p ->
        try { ProactiveIdle.clamp(p[PROACTIVE_IDLE] ?: ProactiveIdle.DEFAULT) } catch (_: ClassCastException) { ProactiveIdle.DEFAULT }
    }

    suspend fun setProactiveIdleMinutes(v: Int) { ds.edit { it[PROACTIVE_IDLE] = ProactiveIdle.clamp(v) } }

    /** The last message the character sent on its own; while it is still the newest message of its session, the user has not replied. */
    val proactiveMessageId: Flow<Long?> = data.map { p -> try { p[PROACTIVE_MESSAGE] } catch (_: ClassCastException) { null } }

    suspend fun setProactiveMessageId(id: Long?) {
        ds.edit { if (id == null) it.remove(PROACTIVE_MESSAGE) else it[PROACTIVE_MESSAGE] = id }
    }

    /** Epoch millis of the last failed attempt to speak first; the next attempt waits the idle time after it. */
    val proactiveFailedAt: Flow<Long?> = data.map { p -> try { p[PROACTIVE_FAILED_AT] } catch (_: ClassCastException) { null } }

    suspend fun setProactiveFailedAt(epochMillis: Long?) {
        ds.edit { if (epochMillis == null) it.remove(PROACTIVE_FAILED_AT) else it[PROACTIVE_FAILED_AT] = epochMillis }
    }

    /** The delays still running when the app was last closed, so a restart keeps the remaining wait. */
    suspend fun pendingReplies(): List<PendingReply> = data.first().let { p ->
        try {
            p[PENDING]?.split(';')?.mapNotNull { e ->
                val (s, d) = e.split(':').takeIf { it.size == 2 } ?: return@mapNotNull null
                val sid = s.toLongOrNull() ?: return@mapNotNull null
                val dl = d.toLongOrNull() ?: return@mapNotNull null
                PendingReply(sid, dl)
            }.orEmpty()
        } catch (_: ClassCastException) { emptyList() }
    }

    /** Records (or replaces) the wait of one session. */
    suspend fun putPendingReply(r: PendingReply) = updatePending { it.filter { e -> e.sessionId != r.sessionId } + r }

    /** Forgets the wait of [sessionId] (null = of every session). */
    suspend fun removePendingReply(sessionId: Long?) = updatePending { l -> if (sessionId == null) emptyList() else l.filter { it.sessionId != sessionId } }

    private suspend fun updatePending(f: (List<PendingReply>) -> List<PendingReply>) {
        ds.edit { p ->
            val cur = try {
                p[PENDING]?.split(';')?.mapNotNull { e ->
                    val parts = e.split(':'); val sid = parts.getOrNull(0)?.toLongOrNull(); val d = parts.getOrNull(1)?.toLongOrNull()
                    if (parts.size == 2 && sid != null && d != null) PendingReply(sid, d) else null
                }.orEmpty()
            } catch (_: ClassCastException) { emptyList() }
            val next = f(cur)
            if (next.isEmpty()) p.remove(PENDING) else p[PENDING] = next.joinToString(";") { "${it.sessionId}:${it.deadlineEpochMs}" }
        }
    }

    private companion object {
        val HISTORY_TRANSPARENCY = floatPreferencesKey("history.transparency")
        val DELAYED_REPLY = booleanPreferencesKey("reply.delayed")
        val PENDING = stringPreferencesKey("reply.pending")
        val PROACTIVE_ENABLED = booleanPreferencesKey("proactive.enabled")
        val PROACTIVE_IDLE = intPreferencesKey("proactive.idleMinutes")
        val PROACTIVE_FAILED_AT = longPreferencesKey("proactive.failedAt")
        val PROACTIVE_MESSAGE = longPreferencesKey("proactive.messageId")
        val VOICE_PITCH = floatPreferencesKey("voice.pitch")
        val VOICE_RATE = floatPreferencesKey("voice.rate")
        val VOICE_ENGINE = stringPreferencesKey("voice.engine")
        val VOICE_NAME = stringPreferencesKey("voice.name")
        val VOICE_MODE = booleanPreferencesKey("voice.enabled")
        val ONBOARDING_DONE = booleanPreferencesKey("onboarding.done")
        val CONSENT_AT = longPreferencesKey("consent.acceptedAt")
        fun providerModelKey(p: Provider) = stringPreferencesKey("llm.model.${p.name}")
        val PROVIDER = stringPreferencesKey("llm.provider")
        val MODEL = stringPreferencesKey("llm.model")
        val NOTION_DB = stringPreferencesKey("notion.databaseId")
        val BACKUP_ENABLED = booleanPreferencesKey("backup.enabled")
        val BACKUP_PULL_ENABLED = booleanPreferencesKey("backup.pullEnabled")
        val BACKUP_DB = stringPreferencesKey("backup.databaseId")
        val BACKUP_NOT_BEFORE = longPreferencesKey("backup.notBefore")
        val NOTION_DB_INFO = stringPreferencesKey("notion.databaseInfo")
        val BG_PATH = stringPreferencesKey("background.path")
        val BG_TYPE = stringPreferencesKey("background.type")
        val SELECTED_CHARACTER = longPreferencesKey("chat.selectedCharacterId")
    }
}
