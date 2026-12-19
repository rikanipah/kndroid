package com.incremental.reading

import android.content.ContextWrapper
import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import java.io.File

class SyntheticContext(private val root: File): ContextWrapper(null) {
    init {
        check(root.canonicalPath.matches(Regex("/data/local/tmp/kn229-[a-f0-9]{32}/[a-z0-9]+")))
        check(root.isDirectory || root.mkdir())
    }
    override fun getApplicationContext(): Context = this
    override fun getDatabasePath(name: String): File {
        check(name == "library.sqlite")
        return File(root, name)
    }
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
        handler: DatabaseErrorHandler?): SQLiteDatabase =
        SQLiteDatabase.openDatabase(getDatabasePath(name).path, factory, SQLiteDatabase.CREATE_IF_NECESSARY, handler)
}

internal fun syntheticDb(root: File) = Db(SyntheticContext(root))
internal val injectSqlFaults = false
internal fun interruptSynthetic(db: Db) {
    check(db.writableDatabase.inTransaction())
    System.err.println("PASS interruption inside Android SQLite write transaction")
    android.os.Process.killProcess(android.os.Process.myPid())
    error("模拟中断失败")
}
