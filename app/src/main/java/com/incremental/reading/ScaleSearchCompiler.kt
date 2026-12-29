package com.incremental.reading

import android.database.sqlite.SQLiteDatabase
import org.json.JSONObject
import java.util.Locale

/**
 * 大库（scaleMode）Anki / PC 搜索语法 SQL 编译器：
 * 前缀与语法树解析统一委托共享 Rust 核心 `kn-domain`（`parseCardSearch` + `parseSearchAst`），
 * 本文件仅负责参数化 SQLite 条件发射，杜绝 SQL 注入且零重复解析逻辑。
 */
internal object ScaleSearchCompiler {
    internal data class CompiledSearch(
        val sql: String? = null,
        val args: List<String> = emptyList(),
        val usedFts: Boolean = false,
        val needsBoundedLike: Boolean = false,
        val error: String? = null,
    )

    private class ParseError(message: String) : Exception(message)

    /** 展开容器子树全部 ID（对齐桌面/小库 subtreeIds，选中父牌组或父文件夹时包含所有子级）。 */
    fun subtreeContainerIds(sql: SQLiteDatabase, zone: String, rootId: String): List<String> {
        val children = HashMap<String, MutableList<String>>()
        sql.rawQuery("SELECT id, parent_id FROM main.scale_containers WHERE zone=?", arrayOf(zone)).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val parent = if (c.isNull(1)) "" else c.getString(1)
                children.getOrPut(parent) { ArrayList() }.add(id)
            }
        }
        val out = ArrayList<String>()
        val seen = HashSet<String>()
        val stack = ArrayDeque<String>()
        stack.addLast(rootId)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            if (!seen.add(cur)) continue
            out.add(cur)
            children[cur]?.forEach { stack.addLast(it) }
        }
        return out
    }

    fun compile(sql: SQLiteDatabase, query: String, ftsEngine: String, now: Long, studyHour: Int = 4, actualHour: Int = 0): CompiledSearch {
        val parsedPrefix = CoreNative.callDomain("parseCardSearch", JSONObject().put("query", query)) as? JSONObject
        val kinds = ArrayList<String>()
        parsedPrefix?.optJSONArray("kinds")?.let { arr ->
            for (i in 0 until arr.length()) arr.optString(i).takeIf { it.isNotBlank() }?.let { kinds.add(it) }
        }
        val tag = parsedPrefix?.let { if (it.isNull("tag")) null else it.optString("tag") }
        val rest = parsedPrefix?.optString("text", query.trim()) ?: query.trim()

        val tail = compileTerms(sql, rest, ftsEngine, now, studyHour, actualHour)
        if (tail.error != null || (kinds.isEmpty() && tag == null)) return tail
        val clauses = mutableListOf<String>()
        val args = mutableListOf<String>()
        if (kinds.isNotEmpty()) clauses.add("n.kind IN (" + kinds.joinToString(",") { "?" } + ")")
        args.addAll(kinds)
        if (tag != null) {
            val lowerTag = tag.lowercase(Locale.ROOT)
            val check = if (lowerTag in setOf("hold", "leech", "later", "buried")) "t.tag=?" else "instr(lower(t.tag),?)>0"
            clauses.add("EXISTS(SELECT 1 FROM main.scale_node_tags t WHERE t.nid=n.nid AND $check)")
            args.add(lowerTag)
        }
        tail.sql?.let { clauses.add("($it)") }
        return tail.copy(sql = clauses.joinToString(" AND "), args = args + tail.args)
    }

    private fun compileTerms(sql: SQLiteDatabase, trimmed: String, ftsEngine: String, now: Long, studyHour: Int, actualHour: Int): CompiledSearch {
        if (trimmed.isEmpty()) return CompiledSearch()
        val parsed = CoreNative.callDomain("parseSearchAst", JSONObject().put("query", trimmed)) as? JSONObject
            ?: return CompiledSearch(error = "搜索语法解析失败")
        val err = parsed.optString("error", "").takeIf { it.isNotBlank() }
        if (err != null) return CompiledSearch(error = err)
        val ast = parsed.optJSONObject("ast") ?: return CompiledSearch()

        val ctx = EmitCtx(sql, ftsEngine, now, studyHour, actualHour)
        return try {
            val clause = emitNode(ast, ctx)
            CompiledSearch(
                sql = clause,
                args = ctx.args,
                usedFts = ctx.usedFts,
                needsBoundedLike = ctx.needsBoundedLike,
            )
        } catch (e: ParseError) {
            CompiledSearch(error = e.message ?: "搜索语法有误")
        }
    }

    private class EmitCtx(
        val sql: SQLiteDatabase,
        val ftsEngine: String,
        val now: Long,
        val studyHour: Int,
        val actualHour: Int,
    ) {
        fun since(text: String, hour: Int): Long {
            val days = (text.toLongOrNull() ?: 365000L).coerceIn(1L, 365000L)
            return ScaleStore.offsetStudyDayStartMs(now, hour, 1 - days.toInt())
        }
        val args = ArrayList<String>()
        var usedFts = false
        var needsBoundedLike = false
        private val pathCache = HashMap<String, List<Pair<String, String>>>()

        fun containerPaths(zone: String): List<Pair<String, String>> = pathCache.getOrPut(zone) {
            val rows = ArrayList<Triple<String, String?, String>>()
            val byId = HashMap<String, Pair<String?, String>>()
            sql.rawQuery("SELECT id, parent_id, title FROM main.scale_containers WHERE zone=?", arrayOf(zone)).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val p = if (c.isNull(1)) null else c.getString(1)
                    val title = c.getString(2)
                    rows.add(Triple(id, p, title))
                    byId[id] = p to title
                }
            }
            rows.map { (id, _, _) ->
                val segs = ArrayList<String>()
                val seen = HashSet<String>()
                var cur: String? = id
                while (cur != null && seen.add(cur)) {
                    val info = byId[cur] ?: break
                    segs.add(0, info.second)
                    cur = info.first
                }
                id to segs.joinToString("/").replace("::", "/").lowercase(Locale.ROOT)
            }
        }
    }

    private fun emitNode(node: JSONObject, ctx: EmitCtx): String = when (node.optString("type")) {
        "and" -> {
            val items = node.optJSONArray("items")
            val parts = ArrayList<String>()
            if (items != null) for (i in 0 until items.length()) parts.add(emitNode(items.getJSONObject(i), ctx))
            "(" + parts.joinToString(" AND ") + ")"
        }
        "or" -> {
            val items = node.optJSONArray("items")
            val parts = ArrayList<String>()
            if (items != null) for (i in 0 until items.length()) parts.add(emitNode(items.getJSONObject(i), ctx))
            "(" + parts.joinToString(" OR ") + ")"
        }
        "not" -> "(NOT " + emitNode(node.getJSONObject("inner"), ctx) + ")"
        "term" -> emitTerm(node.getJSONObject("term"), ctx)
        else -> "1=1"
    }

    private fun emitTerm(term: JSONObject, ctx: EmitCtx): String {
        val field = term.optString("field", "")
        val value = term.optString("value", "")
        val key = term.optString("key", "")
        val op = term.optString("op", "")
        val negated = term.optBoolean("negated", false)
        val clause = when (field) {
            "deck" -> emitContainerField("review", "n.deck_id", value, "n.kind='cloze'", ctx)
            "system" -> emitContainerField("system", "n.system_folder_id", value, null, ctx)
            "folder" -> {
                val todoPart = emitContainerField("todo", "n.folder_id", value, null, ctx)
                val sysPart = emitContainerField("system", "n.system_folder_id", value, null, ctx)
                "($todoPart OR $sysPart)"
            }
            "tag" -> emitTag(value, ctx)
            "is" -> emitState(value, ctx)
            "prop" -> emitProp(key, op, value, ctx)
            "review" -> emitReview(op.ifEmpty { "<=" }, value, ctx)
            "rated" -> emitRated(value, ctx)
            "added" -> emitAdded(value, ctx)
            "edited" -> emitEdited(value, ctx)
            else -> emitKeyword(value, ctx)
        }
        return if (negated) "(NOT ($clause))" else "($clause)"
    }

    private fun emitContainerField(zone: String, col: String, value: String, extraGuard: String?, ctx: EmitCtx): String {
        val needle = value.replace("::", "/").lowercase(Locale.ROOT)
        val matched = ctx.containerPaths(zone).filter { it.second.contains(needle) }.map { it.first }
        if (matched.isEmpty()) return "1=0"
        val ph = matched.joinToString(",") { "?" }
        ctx.args.addAll(matched)
        return if (extraGuard != null) "($extraGuard AND $col IN ($ph))" else "($col IN ($ph))"
    }

    private fun emitTag(value: String, ctx: EmitCtx): String {
        val norm = value.replace("::", "/").trim().lowercase(Locale.ROOT)
        if (norm.isEmpty()) return "1=1"
        val bare = norm.removePrefix("user:")
        val user = "user:$bare"
        ctx.args.add(bare); ctx.args.add("$bare/%"); ctx.args.add(user); ctx.args.add("$user/%")
        return "EXISTS (SELECT 1 FROM main.scale_node_tags t WHERE t.nid=n.nid AND (lower(t.tag)=? OR lower(t.tag) LIKE ? OR lower(t.tag)=? OR lower(t.tag) LIKE ?))"
    }

    private fun emitState(v: String, ctx: EmitCtx): String {
        val nowStr = ctx.now.toString()
        return when (v) {
            "new" -> "n.kind='cloze' AND n.review_stage=0"
            "learning" -> "n.kind='cloze' AND n.review_stage IN (1,3)"
            "review" -> "n.kind='cloze' AND n.review_stage=2"
            "suspended", "paused" -> "n.kind='cloze' AND n.review_enabled=0 AND n.hold=0"
            "hold" -> "(n.hold=1 OR EXISTS (SELECT 1 FROM main.scale_node_tags t WHERE t.nid=n.nid AND lower(t.tag)='hold'))"
            "leech" -> "EXISTS (SELECT 1 FROM main.scale_node_tags t WHERE t.nid=n.nid AND lower(t.tag) IN ('leech','user:leech'))"
            "buried" -> {
                ctx.args.add(nowStr); ctx.args.add(nowStr)
                "((n.kind='cloze' AND n.review_enabled=1 AND n.review_buried_until>?) OR (NOT (n.kind='cloze' AND n.review_enabled=1) AND n.reading_buried_until>?) OR EXISTS (SELECT 1 FROM main.scale_node_tags t WHERE t.nid=n.nid AND lower(t.tag)='buried'))"
            }
            "blocked" -> {
                ctx.args.add(nowStr)
                "n.kind='cloze' AND EXISTS (SELECT 1 FROM main.scale_node_edges e JOIN main.scale_nodes p ON p.nid=e.src_nid WHERE e.dst_nid=n.nid AND e.kind='prerequisite' AND p.review_enabled=1 AND p.review_due_at<=?)"
            }
            "due" -> {
                ctx.args.add(nowStr); ctx.args.add(nowStr); ctx.args.add(nowStr); ctx.args.add(nowStr)
                "((n.kind='cloze' AND n.review_enabled=1 AND n.hold=0 AND n.review_buried_until<=? AND n.review_due_at<=?) OR (n.hold=0 AND n.reading_enabled=1 AND NOT (n.kind='cloze' AND n.review_enabled=1) AND n.reading_buried_until<=? AND n.reading_due_at<=?))"
            }
            "push" -> "n.hold=0 AND n.reading_enabled=1 AND NOT (n.kind='cloze' AND n.review_enabled=1)"
            "unscheduled" -> "n.hold=0 AND NOT (n.kind='cloze' AND n.review_enabled=1) AND n.reading_enabled=0"
            "completed" -> "n.kind<>'cloze' AND n.hold=0 AND n.reading_enabled=0"
            "topic" -> "n.kind='topic'"
            "material", "extract" -> "n.kind='material'"
            "cloze" -> "n.kind='cloze'"
            else -> "1=1"
        }
    }

    private fun emitProp(key: String, op: String, value: String, ctx: EmitCtx): String {
        val num = value.trim().toDoubleOrNull() ?: throw ParseError("需要数字：prop:$key$op$value")
        val sqlOp = if (op == "!=") "<>" else op
        return when (key) {
            "priority" -> {
                ctx.args.add(num.toString())
                "n.priority $sqlOp CAST(? AS REAL)"
            }
            "due" -> {
                val bounds = CoreNative.callDomain(
                    "propDueBounds",
                    JSONObject()
                        .put("nowMs", ctx.now)
                        .put("hour", ctx.studyHour)
                        .put("op", op.ifEmpty { "=" })
                        .put("value", num)
                        .put("tz", java.time.ZoneId.of("UTC").id),
                ) as? JSONObject ?: throw ParseError("无法计算相对到期日边界")
                val guard = "n.hold=0 AND ((n.kind='cloze' AND n.review_enabled=1 AND n.review_due_at>0) OR (n.kind<>'cloze' AND n.reading_enabled=1 AND n.reading_due_at>0))"
                val dueExpr = "(CASE WHEN n.kind='cloze' AND n.review_enabled=1 THEN n.review_due_at ELSE n.reading_due_at END)"
                when (bounds.optString("kind")) {
                    "alwaysFalse" -> "1=0"
                    "alwaysTrue" -> guard
                    "range" -> {
                        ctx.args.add(bounds.getLong("minInclusive").toString())
                        ctx.args.add(bounds.getLong("maxExclusive").toString())
                        "$guard AND $dueExpr >= CAST(? AS INTEGER) AND $dueExpr < CAST(? AS INTEGER)"
                    }
                    "outsideRange" -> {
                        ctx.args.add(bounds.getLong("minInclusive").toString())
                        ctx.args.add(bounds.getLong("maxExclusive").toString())
                        "$guard AND ($dueExpr < CAST(? AS INTEGER) OR $dueExpr >= CAST(? AS INTEGER))"
                    }
                    "atLeast" -> {
                        ctx.args.add(bounds.getLong("minInclusive").toString())
                        "$guard AND $dueExpr >= CAST(? AS INTEGER)"
                    }
                    "before" -> {
                        ctx.args.add(bounds.getLong("maxExclusive").toString())
                        "$guard AND $dueExpr < CAST(? AS INTEGER)"
                    }
                    else -> throw ParseError("无效相对到期日边界")
                }
            }
            "ivl" -> {
                ctx.args.add(num.toString())
                "COALESCE(CAST(json_extract(n.extra_json,'$.fsrsState.finalIntervalDays') AS REAL), CAST(json_extract(n.extra_json,'$.fsrsState.scheduledDays') AS REAL), CAST(json_extract(n.extra_json,'$.state.finalIntervalDays') AS REAL), CAST(json_extract(n.extra_json,'$.state.scheduledDays') AS REAL), 0.0) $sqlOp CAST(? AS REAL)"
            }
            "reps" -> {
                ctx.args.add(num.toString())
                "COALESCE(CAST(json_extract(n.extra_json,'$.fsrsState.reps') AS REAL), CAST(json_extract(n.extra_json,'$.state.reps') AS REAL), 0.0) $sqlOp CAST(? AS REAL)"
            }
            "lapses" -> {
                ctx.args.add(num.toString())
                "COALESCE(CAST(json_extract(n.extra_json,'$.fsrsState.lapses') AS REAL), CAST(json_extract(n.extra_json,'$.state.lapses') AS REAL), 0.0) $sqlOp CAST(? AS REAL)"
            }
            "ease" -> {
                ctx.args.add(num.toString())
                "COALESCE(CAST(json_extract(n.extra_json,'$.fsrsState.difficulty') AS REAL), CAST(json_extract(n.extra_json,'$.state.difficulty') AS REAL), 0.0) $sqlOp CAST(? AS REAL)"
            }
            else -> "1=1"
        }
    }

    private fun emitReview(op: String, value: String, ctx: EmitCtx): String {
        val num = value.trim().toDoubleOrNull() ?: throw ParseError("需要数字：review:$op$value")
        val sqlOp = if (op == "!=") "<>" else op
        ctx.args.add(num.toString())
        return "COALESCE(CAST(json_extract(n.extra_json,'$.fsrsState.reps') AS REAL), CAST(json_extract(n.extra_json,'$.state.reps') AS REAL), 0.0) $sqlOp CAST(? AS REAL)"
    }

    private fun emitRated(value: String, ctx: EmitCtx): String {
        val parts = value.split(':')
        val days = parts[0]
        val rating = parts.getOrNull(1)?.toIntOrNull()
        val cutoff = ctx.since(days, ctx.studyHour)
        ctx.args.add(cutoff.toString())
        return if (rating != null) {
            ctx.args.add(rating.toString())
            "EXISTS (SELECT 1 FROM hist.hist_review_log l WHERE l.nid=n.nid AND l.undone_at IS NULL AND l.reviewed_at>=? AND l.rating=?)"
        } else {
            "EXISTS (SELECT 1 FROM hist.hist_review_log l WHERE l.nid=n.nid AND l.undone_at IS NULL AND l.reviewed_at>=?)"
        }
    }

    private fun emitAdded(value: String, ctx: EmitCtx): String {
        val cutoff = ctx.since(value, ctx.actualHour)
        val utc = java.time.format.DateTimeFormatterBuilder().appendInstant(3).toFormatter()
        ctx.args.add(utc.format(java.time.Instant.ofEpochMilli(cutoff)))
        return "n.created_at IS NOT NULL AND n.created_at>=?"
    }

    private fun emitEdited(value: String, ctx: EmitCtx): String {
        val cutoff = ctx.since(value, ctx.actualHour)
        ctx.args.add(cutoff.toString())
        return "n.updated_at>=?"
    }

    private fun emitKeyword(word: String, ctx: EmitCtx): String {
        val trimmed = word.trim()
        if (trimmed.isEmpty()) return "1=1"
        val useFts = ctx.ftsEngine != "like" && (ctx.ftsEngine != "fts5-trigram" || trimmed.length >= 3)
        val tagLike = "%${trimmed.lowercase(Locale.ROOT)}%"
        return if (useFts) {
            ctx.usedFts = true
            ctx.args.add(ScaleStore.escapeFtsQuery(trimmed))
            ctx.args.add(tagLike)
            "(n.nid IN (SELECT rowid FROM fts.nodes_fts WHERE nodes_fts MATCH ?) OR EXISTS (SELECT 1 FROM main.scale_node_tags t WHERE t.nid=n.nid AND lower(t.tag) LIKE ?))"
        } else {
            ctx.needsBoundedLike = true
            val like = "%$trimmed%"
            ctx.args.add(like); ctx.args.add(like); ctx.args.add(like); ctx.args.add(tagLike)
            "(n.title LIKE ? OR n.content LIKE ? OR n.answer LIKE ? OR EXISTS (SELECT 1 FROM main.scale_node_tags t WHERE t.nid=n.nid AND lower(t.tag) LIKE ?))"
        }
    }
}
