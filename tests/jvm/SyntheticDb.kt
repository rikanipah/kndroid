package com.incremental.reading

import android.content.Context
import java.io.File

internal fun syntheticDb(root: File) = Db(Context())
internal val injectSqlFaults = true
internal fun interruptSynthetic(db: Db) = Runtime.getRuntime().halt(73)
