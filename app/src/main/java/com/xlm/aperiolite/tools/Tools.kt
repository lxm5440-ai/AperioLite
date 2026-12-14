package com.xlm.aperiolite.tools
import android.content.Context
import android.content.Intent
import android.provider.AlarmClock
import java.io.File
interface Tool{val name:String;fun available()=true;fun match(text:String):Boolean;fun describe(text:String):String;fun run(ctx:Context,text:String):String}
class OpenAppTool:Tool{override val name="开应用";override fun match(t:String)=t.startsWith("打开");override fun describe(t:String)="打开应用：$t"
 override fun run(ctx:Context,t:String):String{val name=t.removePrefix("打开").trim();val pm=ctx.packageManager
  val app=pm.getInstalledApplications(0).firstOrNull{pm.getApplicationLabel(it).toString().contains(name)}?:return "没找到应用 $name"
  val i=pm.getLaunchIntentForPackage(app.packageName)?:return "应用打不开";i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);ctx.startActivity(i);return "已打开 $name"}}
class AlarmTool:Tool{override val name="闹钟";override fun match(t:String)="闹钟" in t;override fun describe(t:String)="设置闹钟：$t"
 override fun run(ctx:Context,t:String):String{val m=Regex("(\d{1,2})[:：点](\d{0,2})").find(t)?:return "没听清时间"
  val i=Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR,m.groupValues[1].toInt()).putExtra(AlarmClock.EXTRA_MINUTES,m.groupValues[2].toIntOrNull()?:0).putExtra(AlarmClock.EXTRA_SKIP_UI,true).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
  ctx.startActivity(i);return "闹钟已设置"}}
class WeatherTool:Tool{override val name="天气";override fun match(t:String)="天气" in t;override fun describe(t:String)="查天气：$t"
 override fun run(ctx:Context,t:String)="天气直达接口预留：配置城市后返回实时天气"}
class OralTool:Tool{override val name="口腔录入";override fun match(t:String)="口腔" in t||"录入" in t;override fun describe(t:String)="录入口腔登记：$t"
 override fun run(ctx:Context,t:String):String{val dir=File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_DOWNLOADS),"oral-inbox.json")
  dir.writeText("{\"text\":\""+t.replace("\"","")+"\"}");return "已写入收件箱，等待口腔登记确认"}}
interface AccountTool:Tool
fun defaultTools():List<Tool>=listOf(OpenAppTool(),AlarmTool(),WeatherTool(),OralTool())
