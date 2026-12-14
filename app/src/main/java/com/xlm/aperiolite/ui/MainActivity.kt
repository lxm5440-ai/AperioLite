package com.xlm.aperiolite.ui
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.xlm.aperiolite.core.*
import com.xlm.aperiolite.data.*
import com.xlm.aperiolite.tools.*
import com.xlm.aperiolite.voice.SentenceSpeaker
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
class MainActivity:ComponentActivity(){
 override fun onCreate(b:Bundle?){super.onCreate(b);setContent{App()}}
 @Composable fun App(){
  val store=remember{Store(this)};val speaker=remember{SentenceSpeaker(this)}
  var msgs by remember{mutableStateOf(store.loadHistory())}
  var input by remember{mutableStateOf("")};var showSettings by remember{mutableStateOf(false)}
  var pending by remember{mutableStateOf<Pair<Tool,String>?>(null)}
  val tools=remember{defaultTools()}
  MaterialTheme{Column(Modifier.fillMaxSize().padding(12.dp)){
   Row{Text("小欧精简版",style=MaterialTheme.typography.titleLarge);Spacer(Modifier.weight(1f))
    TextButton(onClick={showSettings=!showSettings}){Text("设置")}}
   Text("可用工具："+CapabilityScanner.scan(tools).joinToString("、"),style=MaterialTheme.typography.bodySmall)
   if(showSettings){var base by remember{mutableStateOf(store.baseUrl)};var key by remember{mutableStateOf(store.apiKey)};var model by remember{mutableStateOf(store.model)}
    OutlinedTextField(base,{base=it},label={Text("接口地址 OpenAI兼容")},modifier=Modifier.fillMaxWidth())
    OutlinedTextField(key,{key=it},label={Text("API密钥")},modifier=Modifier.fillMaxWidth())
    OutlinedTextField(model,{model=it},label={Text("模型")},modifier=Modifier.fillMaxWidth())
    Text("纯聊天模型只能聊天，工具任务请选支持工具调用的模型",style=MaterialTheme.typography.bodySmall)
    Button(onClick={store.baseUrl=base;store.apiKey=key;store.model=model;showSettings=false}){Text("保存")}}
   LazyColumn(Modifier.weight(1f)){items(msgs){m->Text((if(m.role=="user")"我：" else "小欧：")+m.text,Modifier.padding(6.dp))}}
   Row{OutlinedTextField(input,{input=it},Modifier.weight(1f),label={Text("给小欧发送消息")})
    Button(onClick={Stop.stop();speaker.stop()}){Text("停止")}
    Button(onClick={
     val text=input.trim();if(text.isEmpty())return@Button;input="";Stop.reset()
     msgs=msgs+Msg("user",text);store.saveHistory(msgs)
     val tool=DirectRouter.route(text,tools)
     if(tool!=null){pending=tool to text}else{
      var reply="";msgs=msgs+Msg("assistant","")
      streamChat(store,msgs.dropLast(1),{chunk->reply+=chunk;speaker.feed(chunk);msgs=msgs.dropLast(1)+Msg("assistant",reply);store.saveHistory(msgs)},{err->msgs=msgs.dropLast(1)+Msg("assistant",err)})
     }}){Text("发送")}}
  }
  pending?.let{(tool,text)->AlertDialog(onDismissRequest={pending=null},title={Text("确认执行")},text={Text(tool.describe(text))},
   confirmButton={TextButton(onClick={val r=tool.run(this,text);TaskLog.log(text+" -> "+r);msgs=msgs+Msg("assistant",r);store.saveHistory(msgs);pending=null}){Text("执行")}},
   dismissButton={TextButton(onClick={pending=null}){Text("取消")}})}
 }}
 fun streamChat(store:Store,history:List<Msg>,onChunk:(String)->Unit,onErr:(String)->Unit){
  if(store.apiKey.isBlank()){onErr("请先在设置填 API 密钥");return}
  val arr=JSONArray();history.forEach{arr.put(JSONObject().put("role",it.role).put("content",it.text))}
  val body=JSONObject().put("model",store.model).put("messages",arr).put("stream",true).toString()
  val req=Request.Builder().url(store.baseUrl.trimEnd('/')+"/chat/completions").header("Authorization","Bearer "+store.apiKey)
   .post(body.toRequestBody("application/json".toMediaType())).build()
  OkHttpClient().newCall(req).enqueue(object:Callback{
   override fun onFailure(c:Call,e:IOException){runOnUiThread{onErr("网络失败："+e.message)}}
   override fun onResponse(c:Call,r:Response){r.body?.source()?.let{src->while(!src.exhausted()&&!Stop.stopped){val line=src.readUtf8Line()?:break
    if(line.startsWith("data:")&&!line.contains("[DONE]")){try{val d=JSONObject(line.removePrefix("data:").trim()).getJSONArray("choices").getJSONObject(0).getJSONObject("delta").optString("content")
     if(d.isNotEmpty())runOnUiThread{onChunk(d)}}catch(_:Exception){}}}}
    if(!r.isSuccessful)runOnUiThread{onErr("请求失败 "+r.code)}}})
 }
}
