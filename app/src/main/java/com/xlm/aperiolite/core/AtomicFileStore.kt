package com.xlm.aperiolite.core

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 全项目统一原子存盘（2026-12-23 重架构第一步抽取）。
 *
 * 以前 Data/CrashLog/BuiltinFileOps/BrowserAutomation/WorkflowTools/
 * PluginFileIo/WorkspaceFiles/CheckpointJournal/ImageEditEnhance/
 * FileOfficeTools 各写一份「临时文件+改名」，语义还各不相同
 * （有的 fsync、有的改名失败退回直写、有的备份轮换、有的回读核对）。
 * 这里收成一份实现，差异用 [Options] 参数保留，各调用点原语义不变：
 * 写一半失败旧文件原样保留、临时文件删掉、不假报成功。
 *
 * 纯 JVM 实现（不碰 Android API），单测可直接跑。
 */
object AtomicFileStore {

    /** 临时文件换到目标的方式。 */
    enum class ReplaceMode {
        /** Files.move 原子移动，个别文件系统不支持时退回普通覆盖移动。 */
        ATOMIC_MOVE,
        /** 目标已有先挪作备份再换入，换入失败把备份挪回。 */
        BACKUP_SWAP,
        /** 只 renameTo；失败按 [Fallback] 处理。 */
        RENAME_ONLY
    }

    /** [ReplaceMode.RENAME_ONLY] 改名失败时的兜底。 */
    enum class Fallback {
        /** 不兜底，直接报失败（旧文件原样保留）。 */
        NONE,
        /** 删临时文件、直写目标（个别文件系统改名覆盖不了时用）。 */
        DIRECT_WRITE,
        /** 把临时文件内容复制覆盖到目标，再删临时文件。 */
        COPY_OVERWRITE
    }

    data class Options(
        /** 写临时文件后 fsync 落盘（断电不丢新内容）。 */
        val fsync: Boolean = false,
        /** 换名后目录项也 fsync（断电后改名不丢；不支持的设备忽略）。 */
        val syncDir: Boolean = false,
        /** 写完核临时文件长度、换完核目标长度，对不上报失败。 */
        val verifyLength: Boolean = false,
        val replaceMode: ReplaceMode = ReplaceMode.ATOMIC_MOVE,
        val fallback: Fallback = Fallback.NONE,
        /** 临时文件用隐藏名（写用户目录时不露半成品、崩了残留也不显眼）。 */
        val hiddenTmp: Boolean = false,
        /** 固定临时文件（工作流的 .tmp，配合 [backupFile] 轮换）。 */
        val fixedTmpFile: File? = null,
        /** 固定备份文件（工作流的 .bak，读时主文件坏了回退它）。 */
        val backupFile: File? = null,
        /** 成功后保留 [backupFile] 不删（下次读的回退源）。 */
        val keepBackup: Boolean = false,
        /** 失败回调（Data 记存盘失败原因用）；父目录为空时不回调。 */
        val onFailure: ((Exception) -> Unit)? = null,
        /** 失败时把异常抛回调用方（调用方要把具体原因说给用户时用）。 */
        val rethrow: Boolean = false
    )

    fun writeText(dest: File, text: String,
                  options: Options = Options()): Boolean =
        writeBytes(dest, text.toByteArray(Charsets.UTF_8), options)

    /**
     * 原子写字节：同目录临时文件写满 → 按 [Options.replaceMode] 换名顶替。
     * 父目录不存在先建；父目录为空（相对路径无父级）直接 false。
     * 任一步失败删临时文件、旧文件原样保留，返回 false（或按
     * [Options.rethrow] 抛回），绝不写一半毁旧数据。
     */
    fun writeBytes(dest: File, bytes: ByteArray,
                   options: Options = Options()): Boolean {
        val parent = dest.parentFile ?: return false
        return try {
            parent.mkdirs()
            val tmp = options.fixedTmpFile
                ?: File(parent, tmpName(dest, options.hiddenTmp))
            try {
                FileOutputStream(tmp).use { out ->
                    out.write(bytes)
                    out.flush()
                    if (options.fsync) out.fd.sync()
                }
                if (options.verifyLength &&
                    tmp.length() != bytes.size.toLong()) {
                    tmp.delete()
                    return false
                }
                if (!replaceWritten(tmp, dest, bytes, options)) {
                    runCatching { tmp.delete() }.onFailure { AppLog.swallowed("AtomicFileStore", it) }
                    return false
                }
                if (options.verifyLength &&
                    !(dest.isFile &&
                        dest.length() == bytes.size.toLong()))
                    return false
                if (options.syncDir) runCatching {
                    FileInputStream(parent).use { it.fd.sync() }
                }.onFailure { AppLog.swallowed("AtomicFileStore", it) }
                true
            } catch (e: Exception) {
                runCatching { tmp.delete() }.onFailure { AppLog.swallowed("AtomicFileStore", it) }
                restoreBackupIfNeeded(dest, options)
                throw e
            }
        } catch (e: Exception) {
            options.onFailure?.invoke(e)
            if (options.rethrow) throw e
            false
        }
    }

    /**
     * 已写好的临时文件换到目标：目标不存在直接改名；已有先挪作
     * 备份再换入，换入失败把备份挪回，不先截断旧文件。
     * [tryDirectRenameFirst] 先试直接改名覆盖（个别文件系统允许），
     * 不行再走备份轮换。失败返回 false，临时文件由调用方处置。
     */
    fun replaceTemp(temp: File, dest: File,
                    tryDirectRenameFirst: Boolean = false): Boolean {
        val parent = dest.parentFile ?: return false
        if (tryDirectRenameFirst &&
            runCatching { temp.renameTo(dest) }.getOrDefault(false) &&
            dest.exists()) return true
        if (!dest.exists()) return runCatching { temp.renameTo(dest) }
            .getOrDefault(false) && dest.exists()
        val backup = File(parent, "." + dest.name + ".bak-" +
            System.nanoTime())
        if (!runCatching { dest.renameTo(backup) }.getOrDefault(false))
            return false
        val moved = runCatching { temp.renameTo(dest) }
            .getOrDefault(false) && dest.exists()
        if (moved) {
            runCatching { backup.delete() }.onFailure { AppLog.swallowed("AtomicFileStore", it) }
            return true
        }
        runCatching { backup.renameTo(dest) }.onFailure { AppLog.swallowed("AtomicFileStore", it) }
        return false
    }

    /**
     * 已写满的临时文件原子移动到目标（流式上传落盘用）：先
     * ATOMIC_MOVE 覆盖占位文件，失败且目标已不在时退回 rename。
     * 目标还在又移不动就报 false，不直写毁目标。
     */
    fun moveAtomic(temp: File, dest: File): Boolean =
        runCatching {
            Files.move(temp.toPath(), dest.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
            true
        }.getOrDefault(false) ||
            (!dest.exists() && temp.renameTo(dest))

    /**
     * 已写满的临时文件转正覆盖目标（模型 .part 转正用）：
     * 先 ATOMIC_MOVE，不支持时退回普通覆盖移动。与
     * [moveAtomic] 分工：那道目标还在又移不动就报失败不
     * 覆盖，这道是调用方已校验新文件、明确要顶替旧文件。
     */
    fun moveAtomicReplace(temp: File, dest: File): Boolean = try {
        try {
            Files.move(temp.toPath(), dest.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING)
        } catch (_: Exception) {
            Files.move(temp.toPath(), dest.toPath(),
                StandardCopyOption.REPLACE_EXISTING)
        }
        true
    } catch (_: Exception) { false }

    /**
     * 不覆盖改名：目标已存在直接 false，绝不顶掉已有文件
     * （认领/重命名/移动到唯一名/坏文件隔离/日志轮转共用）。
     * 异常也 false，调用方按原话术明说失败。
     */
    fun renameNoOverwrite(src: File, dest: File): Boolean =
        !dest.exists() &&
            runCatching { src.renameTo(dest) }.getOrDefault(false)

    private fun replaceWritten(tmp: File, dest: File, bytes: ByteArray,
                               options: Options): Boolean {
        return when (options.replaceMode) {
            ReplaceMode.ATOMIC_MOVE -> {
                try {
                    Files.move(tmp.toPath(), dest.toPath(),
                        StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING)
                } catch (_: Exception) {
                    Files.move(tmp.toPath(), dest.toPath(),
                        StandardCopyOption.REPLACE_EXISTING)
                }
                true
            }
            ReplaceMode.BACKUP_SWAP -> {
                val bak = options.backupFile
                if (bak == null) {
                    replaceTemp(tmp, dest)
                } else {
                    // 固定备份轮换：旧文件改名 .bak 保留（读时回退），
                    // 再改名顶上；任一步失败回滚旧文件。
                    if (dest.exists()) {
                        bak.delete()
                        if (!dest.renameTo(bak)) return false
                    }
                    if (!tmp.renameTo(dest)) {
                        if (bak.exists()) bak.renameTo(dest)
                        return false
                    }
                    true
                }
            }
            ReplaceMode.RENAME_ONLY -> {
                if (tmp.renameTo(dest)) true
                else when (options.fallback) {
                    Fallback.NONE -> false
                    Fallback.DIRECT_WRITE -> {
                        runCatching { tmp.delete() }.onFailure { AppLog.swallowed("AtomicFileStore", it) }
                        FileOutputStream(dest).use { out ->
                            out.write(bytes)
                            out.flush()
                            if (options.fsync) out.fd.sync()
                        }
                        true
                    }
                    Fallback.COPY_OVERWRITE -> {
                        var ok = try {
                            tmp.inputStream().use { ins ->
                                dest.outputStream().use { outs ->
                                    ins.copyTo(outs)
                                }
                            }
                            dest.length() == bytes.size.toLong()
                        } catch (_: Exception) { false }
                        runCatching { tmp.delete() }.onFailure { AppLog.swallowed("AtomicFileStore", it) }
                        ok
                    }
                }
            }
        }
    }

    /** 固定备份模式下主文件没了而备份还在（上次崩在轮换中间），把备份挪回。 */
    private fun restoreBackupIfNeeded(dest: File, options: Options) {
        val bak = options.backupFile ?: return
        if (options.keepBackup && !dest.exists() && bak.exists())
            runCatching { bak.renameTo(dest) }.onFailure { AppLog.swallowed("AtomicFileStore", it) }
    }

    private fun tmpName(dest: File, hidden: Boolean): String =
        (if (hidden) "." else "") + dest.name + ".tmp." +
            System.nanoTime().toString(36) + "." +
            Thread.currentThread().id
}
