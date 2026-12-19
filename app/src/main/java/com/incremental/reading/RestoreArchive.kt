package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile
import org.json.JSONObject

/** 分发包只读预检。仅将两份数据库写入独立暂存目录，不按 ZIP 文件名解包。 */
internal fun checkRestoreArchive(file: File, offer: JSONObject,
    inspect: (SQLiteDatabase, SQLiteDatabase, ZipFile) -> Unit = { _, _, _ -> }) {
    ZipFile(file).use { zip ->
        val seen = hashSetOf<String>()
        val digest = Regex("[a-f0-9]{64}")
        val entries = zip.entries()
        while (entries.hasMoreElements()) {
            val entry = entries.nextElement()
            val name = entry.name
            check(seen.add(name) && !name.contains(92.toChar()))
            check(name.removeSuffix("/").split('/').none { it.isEmpty() || it == "." || it == ".." })
            check(name == "manifest.json" || name == "library/" || name == "library/library.sqlite" ||
                name == "library/history.sqlite" || name.startsWith("library/assets/") || name.startsWith("library/cache/"))
        }
        val meta = checkNotNull(zip.getEntry("manifest.json"))
        check(meta.size in 1L..65536L)
        val data = ByteArray(meta.size.toInt())
        zip.getInputStream(meta).use { input ->
            java.io.DataInputStream(input).readFully(data)
            check(input.read() == -1)
        }
        val manifest = JSONObject(data.decodeToString(throwOnInvalidSequence = true))
        check(manifest.get("app") == "kasaneri" && manifest.get("snapshotVersion") == 1 &&
            manifest.get("schemaVersion") == 48 && digest.matches(manifest.get("assetsSha256") as String))
        val sha = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(65536)
        val dir = java.nio.file.Files.createTempDirectory(file.parentFile!!.toPath(), "check-").toFile()
        try {
            fun extract(db: String): File {
                val entry = checkNotNull(zip.getEntry("library/$db.sqlite"))
                val expected = manifest.get(db + "Sha256") as String
                check(digest.matches(expected) && entry.size in 100L..dir.usableSpace)
                val staged = File(dir, "$db.sqlite")
                var count = 0L
                staged.outputStream().use { output ->
                    zip.getInputStream(entry).use { input ->
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            count += n
                            check(count <= entry.size)
                            sha.update(buffer, 0, n)
                            output.write(buffer, 0, n)
                        }
                    }
                }
                check(count == entry.size && sha.digest().joinToString("") { "%02x".format(it.toInt() and 255) } == expected)
                return staged
            }
            val flags = SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
            SQLiteDatabase.openDatabase(extract("library").path, null, flags).use { main ->
                SQLiteDatabase.openDatabase(extract("history").path, null, flags).use { logs ->
                    DesktopRestoreChecks.verify(main, logs, zip, manifest, offer)
                    inspect(main, logs, zip)
                }
            }
        } finally {
            check(dir.deleteRecursively())
        }
    }
}
