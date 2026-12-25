package com.xlm.aperiolite.backup

/** Local-file backup uses the same authenticated encrypted envelope as cloud backup. */
internal object LocalBackup {
    const val FILE_NAME = "AperioLite-Backup.ap2backup"

    fun seal(payloadJson: String, password: String): Pair<String?, String> =
        BackupPack.seal(payloadJson, password)

    fun open(envelope: String, password: String): Pair<String?, String> =
        BackupPack.open(envelope, password)
}
