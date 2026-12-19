package com.incremental.reading
import android.content.Context
import java.io.File
fun main(args:Array<String>){
 checkRestoreBarrier(Db(Context()),File(args[0]),args[1],args[2],args[3])
 System.err.println("PASS "+args[3])
}
