package com.xlm.aperiolite.backup
interface CloudBackup{fun backupNow():String;fun restore():String;fun setAuto(days:Int)}
class JianguoyunBackup:CloudBackup{override fun backupNow()="坚果云一键备份预留";override fun restore()="一键恢复预留";override fun setAuto(days:Int){}}
