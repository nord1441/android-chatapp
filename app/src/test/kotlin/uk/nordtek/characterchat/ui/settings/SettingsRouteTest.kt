package uk.nordtek.characterchat.ui.settings

import org.junit.Assert.assertEquals
import org.junit.Test

class SettingsRouteTest {
    @Test
    fun backPopsOneLevel_restoreGoesBackToTheBackupSettings() {
        assertEquals(SettingsRoute.Backup, SettingsRoute.BackupRestore.parent)
        for (r in SettingsRoute.entries.filter { it != SettingsRoute.BackupRestore }) assertEquals(r.name, SettingsRoute.Home, r.parent)
    }
}
