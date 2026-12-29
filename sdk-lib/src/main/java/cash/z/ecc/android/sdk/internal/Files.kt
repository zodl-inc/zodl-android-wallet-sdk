package cash.z.ecc.android.sdk.internal

import android.content.Context
import cash.z.ecc.android.sdk.internal.ext.canWriteSuspend
import cash.z.ecc.android.sdk.internal.ext.existsSuspend
import cash.z.ecc.android.sdk.internal.ext.getNoBackupFilesDirSuspend
import cash.z.ecc.android.sdk.internal.ext.mkdirsSuspend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Because the filesystem is a shared resource, this declares the filenames that the SDK is using
 * in one centralized place.
 */
internal object Files {
    /**
     * Subdirectory under the Android "no backup" directory which is owned by the SDK.
     */
    const val NO_BACKUP_SUBDIRECTORY = "co.electricoin.zcash" // $NON-NLS

    /**
     * Subdirectory under [NO_BACKUP_SUBDIRECTORY] for Tor client data.
     */
    const val TOR_SUBDIR = "tor"

    private val accessMutex = Mutex()

    /**
     * The migration's own Tor directory of earlier versions, unused since the migration takes a handle
     * of the client of [TOR_SUBDIR]. Deleted once per process, best effort.
     */
    private const val LEGACY_MIGRATION_TOR_SUBDIR = "tor_migration"

    private val legacyMigrationTorDirChecked = AtomicBoolean(false)

    /**
     * @return Subdirectory of the "no_backup" directory that is owned by the SDK.  The returned
     * directory will exist when this method returns.
     *
     * As we use a suspend version of the file operations here, we protect the operations with mutex
     * to prevent multiple threads to invoke the function at the same time.
     */
    suspend fun getZcashNoBackupSubdirectory(context: Context): File {
        val dir = File(context.getNoBackupFilesDirSuspend(), NO_BACKUP_SUBDIRECTORY)

        accessMutex.withLock {
            if (!dir.existsSuspend()) {
                if (!dir.mkdirsSuspend()) {
                    error("${dir.absolutePath} directory does not exist and could not be created")
                }
            }

            if (!dir.canWriteSuspend()) {
                error("${dir.absolutePath} directory is not writable")
            }
        }
        return dir
    }

    suspend fun getTorDir(context: Context): File {
        val parent = getZcashNoBackupSubdirectory(context)
        deleteLegacyMigrationTorDir(parent)
        return File(parent, TOR_SUBDIR)
    }

    private suspend fun deleteLegacyMigrationTorDir(parent: File) {
        if (!legacyMigrationTorDirChecked.compareAndSet(false, true)) return
        withContext(Dispatchers.IO) {
            File(parent, LEGACY_MIGRATION_TOR_SUBDIR).takeIf { it.exists() }?.deleteRecursively()
        }
    }
}
