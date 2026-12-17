package io.github.neutronlyrichook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PrivateDatabaseBackupTest {
    @Test
    fun acceptsNativeAndModuleDatabasesInBothPrivateStorageAreas() {
        assertTrue(PrivateDatabaseBackup.validKey("ce/files/NeutronMP/neutronmp.db"))
        assertTrue(PrivateDatabaseBackup.validKey("ce/no_backup/nlh-music-memories.db"))
        assertTrue(PrivateDatabaseBackup.validKey("de/databases/player"))
        assertTrue(PrivateDatabaseBackup.validKey("ce/app_custom/library"))
    }

    @Test
    fun rejectsTraversalSidecarsAndItsOwnStagingDirectory() {
        for (key in listOf(
            "/ce/databases/track.db", "ce/databases/../track.db", "ce/cache/nlh-library/track.db",
            "ce/files/..\\databases\\track.db", "ce/no_backup/nlh-db-backup/pending/db-0.sqlite",
            "de/databases/track.db-wal", "ce/databases/track.db-shm", "ce/databases/track.db-journal"
        )) assertFalse(key, PrivateDatabaseBackup.validKey(key))
    }
}
