package android.database.sqlite
import android.content.*
import org.json.*

abstract class SQLiteOpenHelper(c:Context,n:String,f:Any?,v:Int) {
    val writableDatabase by lazy { SQLiteDatabase().also { onCreate(it) } }
    val readableDatabase get()=writableDatabase
    abstract fun onCreate(db:SQLiteDatabase)
    abstract fun onUpgrade(db:SQLiteDatabase,oldVersion:Int,newVersion:Int)
}
class Cursor(val rows:JSONArray):AutoCloseable {
    var pos=-1
    fun moveToFirst():Boolean {pos=0;return pos<rows.length()}
    fun moveToNext():Boolean {pos++;return pos<rows.length()}
    fun isNull(i:Int)=rows.getJSONArray(pos).isNull(i)
    fun getString(i:Int)=rows.getJSONArray(pos).getString(i)
    fun getLong(i:Int)=rows.getJSONArray(pos).getLong(i)
    fun getInt(i:Int)=rows.getJSONArray(pos).getInt(i)
    override fun close(){}
}
class SQLiteDatabase(private val file:String? = null):AutoCloseable {
    override fun close() {}
    companion object {
        const val CONFLICT_IGNORE=4;const val CONFLICT_REPLACE=5
        const val OPEN_READONLY=1;const val NO_LOCALIZED_COLLATORS=16
        fun openDatabase(path:String,factory:Any?,flags:Int): SQLiteDatabase {
            check(flags==(OPEN_READONLY or NO_LOCALIZED_COLLATORS))
            return SQLiteDatabase(path)
        }
    }
    private var success=false
    private fun sql(s:String,args:List<Any?> = emptyList()):JSONObject{
        println(JSONObject().put("file",file).put("sql",s).put("args",JSONArray(args)))
        return JSONObject(readln())
    }
    inner class Statement(private val text:String):AutoCloseable {
        private lateinit var key:String
        fun bindString(i:Int,value:String){check(i==1);key=value}
        fun simpleQueryForString():String? = rawQuery(text,arrayOf(key)).use {
            check(it.moveToFirst())
            if(it.isNull(0)) null else it.getString(0)
        }
        override fun close(){}
    }
    fun compileStatement(s:String)=Statement(s)
    fun execSQL(s:String){sql(s)}
    fun beginTransaction(){success=false;execSQL("BEGIN IMMEDIATE")}
    fun setTransactionSuccessful(){success=true}
    fun endTransaction()=execSQL(if(success)"COMMIT" else "ROLLBACK")
    fun rawQuery(s:String,args:Array<String>?)=Cursor(sql(s,args?.toList()?:emptyList()).getJSONArray("rows"))
    fun insertOrThrow(t:String,n:String?,cv:ContentValues)=insertWithOnConflict(t,n,cv,0)
    fun insertWithOnConflict(t:String,n:String?,cv:ContentValues,m:Int):Long{
        val mode=when(m){4->"OR IGNORE";5->"OR REPLACE";else->""}
        val r=sql("INSERT $mode INTO $t ("+cv.keys.joinToString(",")+") VALUES ("+cv.keys.joinToString(","){"?"}+")",cv.values.toList())
        return if(r.getInt("changes")==1) 1L else -1L
    }
    fun delete(t:String,w:String,a:Array<String>)=sql("DELETE FROM $t WHERE $w",a.toList()).getInt("changes")
    fun update(t:String,cv:ContentValues,w:String,a:Array<String>)=sql("UPDATE $t SET "+cv.keys.joinToString(","){it+"=?"}+" WHERE $w",cv.values.toList()+a.toList()).getInt("changes")
}
