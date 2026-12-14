package com.xlm.aperiolite.core
import com.xlm.aperiolite.tools.Tool
object CapabilityScanner{fun scan(tools:List<Tool>)=tools.filter{it.available()}.map{it.name}}
object DirectRouter{fun route(text:String,tools:List<Tool>):Tool?=tools.firstOrNull{it.match(text)}}
object TaskLog{val entries=mutableListOf<String>();fun log(s:String){entries+=s};fun learnHint():String=entries.takeLast(5).joinToString(";")}
object Stop{ @Volatile var stopped=false; fun stop(){stopped=true}; fun reset(){stopped=false}}
interface Plugin{val name:String;fun tools():List<Tool>}
interface PcLink{fun send(task:String):String}
interface WakeEngine{fun start()}
interface ShizukuChannel{fun available():Boolean}
interface ScreenReader{fun read():String}
