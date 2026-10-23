package uk.nordtek.characterchat.character

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import uk.nordtek.characterchat.avatar.EmotionMapping
import uk.nordtek.characterchat.data.CharacterDao
import uk.nordtek.characterchat.data.CharacterEntity

class CharacterRepository(private val dao: CharacterDao) {
    fun observeAll(): Flow<List<Character>> = dao.observeAll().map { list -> list.map { it.toDomain() } }

    suspend fun save(c: Character): Long = dao.upsert(c.toEntity())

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
