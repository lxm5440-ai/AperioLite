package com.xlm.aperiolite.data
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
data class Msg(val role:String,val text:String)
class Store(ctx:Context){
 private val sp=ctx.getSharedPreferences("lite",Context.MODE_PRIVATE)
 var baseUrl:String get()=sp.getString("base","https://open.bigmodel.cn/api/paas/v4/")!!; set(v){sp.edit().putString("base",v).apply()}
 var apiKey:String get()=sp.getString("key","")!!; set(v){sp.edit().putString("key",v).apply()}
 var model:String get()=sp.getString("model","glm-4-flash")!!; set(v){sp.edit().putString("model",v).apply()}
 fun saveHistory(list:List<Msg>){val a=JSONArray();list.forEach{a.put(JSONObject().put("r",it.role).put("t",it.text))};sp.edit().putString("history",a.toString()).apply()}
 fun loadHistory():List<Msg>{val a=JSONArray(sp.getString("history","[]"));return List(a.length()){val o=a.getJSONObject(it);Msg(o.getString("r"),o.getString("t"))}}
}
