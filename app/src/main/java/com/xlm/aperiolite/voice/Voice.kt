package com.xlm.aperiolite.voice
import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale
class SentenceSpeaker(ctx:Context){
 private var tts:TextToSpeech?=null;private var buf=""
 init{tts=TextToSpeech(ctx){if(it==TextToSpeech.SUCCESS)tts?.language=Locale.CHINA}}
 fun feed(chunk:String){buf+=chunk;while(true){val i=buf.indexOfFirst{it in "。！？\n"};if(i<0)break;val s=buf.substring(0,i+1);buf=buf.substring(i+1);tts?.speak(s,TextToSpeech.QUEUE_ADD,null,s.hashCode().toString())}}
 fun stop(){tts?.stop();buf=""}
}
