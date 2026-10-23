package uk.nordtek.characterchat.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "characters")
data class CharacterEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val displayName: String,
    val modelPmx: String?,
    val persona: String,
    val idleVmdsJson: String,
    val emotionMapJson: String,
    val x: Float,
    val y: Float,
    val scale: Float,
    val rotYDeg: Float,
)
