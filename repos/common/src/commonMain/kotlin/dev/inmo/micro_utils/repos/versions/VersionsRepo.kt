package dev.inmo.micro_utils.repos.versions

import dev.inmo.micro_utils.repos.Repo

/**
 * Tracks migration progress separately for each table. Implementations must run callbacks
 * on the target storage and record only completed steps. The stored version determines
 * where a subsequent call resumes.
 *
 * @param T Receiver on which the caller creates or migrates a table.
 */
interface VersionsRepo<T> : Repo {
    /**
     * Brings [tableName] up to [version]. If no version is recorded, invoke [onCreate]
     * first and start migrations at zero. Invoke [onUpdate] once per integer step in
     * ascending order, recording each new version only after that callback succeeds.
     *
     * A stored version at or above the target requires no work. Propagate callback failures
     * and leave the failed step unrecorded. Callers should account for partial changes when
     * the storage provides no transaction across a callback and its version update.
     *
     * @param tableName Identifies the table within the storage.
     * @param version Target schema version, normally starting at one.
     * @param onCreate Initializes an unversioned table before its first migration.
     * @param onUpdate Migrates from the last completed version to the next one.
     */
    suspend fun setTableVersion(
        tableName: String,
        version: Int,
        onCreate: suspend T.() -> Unit = {},
        onUpdate: suspend T.(from: Int, to: Int) -> Unit = { _, _ ->}
    )
}
