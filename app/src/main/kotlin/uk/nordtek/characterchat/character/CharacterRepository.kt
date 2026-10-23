package uk.nordtek.characterchat.character

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import uk.nordtek.characterchat.avatar.EmotionMapping
import uk.nordtek.characterchat.data.CharacterDao
import uk.nordtek.characterchat.data.CharacterEntity

class CharacterRepository(private val dao: CharacterDao) {
    fun observeAll(): Flow<List<Character>> = dao.observeAll().map { list -> list.map { it.toDomain() } }

    /** Inserts (id 0) or updates in place; returns the row id. */
    suspend fun save(c: Character): Long {
        val rowId = dao.upsert(c.toEntity())
        // @Upsert returns -1 when it updated an existing row instead of inserting.
        return if (rowId == -1L) c.id else rowId
    }

    suspend fun delete(id: Long) = dao.delete(id)

    suspend fun get(id: Long): Character? = dao.get(id)?.toDomain()
}

private fun Character.toEntity() = CharacterEntity(
    id = id,
    displayName = displayName,
    modelPmx = modelPmx,
    persona = persona,
    idleVmdsJson = EmotionMapping.encodeList(idleVmds),
    emotionMapJson = EmotionMapping.encode(emotionMap),
    x = transform.x,
    y = transform.y,
    scale = transform.scale,
    rotYDeg = transform.rotYDeg,
)

private fun CharacterEntity.toDomain() = Character(
    id = id,
    displayName = displayName,
    modelPmx = modelPmx,
    persona = persona,
    idleVmds = EmotionMapping.decodeList(idleVmdsJson),
    emotionMap = EmotionMapping.decode(emotionMapJson),
    transform = Transform(x, y, scale, rotYDeg),
)
