package com.xlm.aperiolite.core

import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-wide serialized atomic text writes.
 *
 * A unique temporary file prevents collisions between independent store instances;
 * the canonical-path lock also serializes writers targeting the same destination.
 */
object AtomicFileWriter {
    private val locks = ConcurrentHashMap<String, Any>()

    fun writeText(target: File, content: String): Result<Unit> = runCatching {
        val destination = target.absoluteFile
        val parent = destination.parentFile
            ?: throw IllegalArgumentException("目标文件缺少父目录")
        if (!parent.exists() && !parent.mkdirs() && !parent.isDirectory) {
            throw IllegalStateException("无法创建持久化目录: ${parent.absolutePath}")
        }
        val lock = locks.computeIfAbsent(destination.canonicalPath) { Any() }
        synchronized(lock) {
            val temp = File(parent, ".${destination.name}.${UUID.randomUUID()}.tmp")
            try {
                FileOutputStream(temp).use { output ->
                    output.write(content.toByteArray(StandardCharsets.UTF_8))
                    output.fd.sync()
                }
                try {
                    Files.move(
                        temp.toPath(),
                        destination.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING
                    )
                } catch (unsupported: AtomicMoveNotSupportedException) {
                    AppLog.log("AtomicFileWriter", "文件系统不支持原子改名，降级为同目录替换移动")
                    Files.move(temp.toPath(), destination.toPath(), StandardCopyOption.REPLACE_EXISTING)
                }
            } finally {
                if (temp.exists()) temp.delete()
            }
        }
    }
}
