package com.xlm.aperiolite.backup
import com.xlm.aperiolite.tools.ToolResult
/** 云备份预留：未接通就明说失败，不假装备份成功。 */
interface CloudBackup {
    fun backupNow(): ToolResult
    fun restore(): ToolResult
    fun setAuto(days: Int)
}
class JianguoyunBackup : CloudBackup {
    override fun backupNow() = ToolResult(false, "坚果云一键备份还没接通，未备份")
    override fun restore() = ToolResult(false, "一键恢复还没接通，未恢复")
    override fun setAuto(days: Int) { }
}
