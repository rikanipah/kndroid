package com.incremental.reading

// 固定校验值由桌面 makeContentVersion 生成，覆盖中文、换行、引号、斜线和非 BMP 字符。
fun main() {
    val value = mapOf("kind" to "cloze", "parentId" to "f", "sourceId" to null, "title" to "中文/😀",
        "content" to "正文\n\"\\", "answer" to "答", "position" to 1, "priority" to 5,
        "priorityScale" to "ascending-v1", "anchor" to null)
    fun row(id: String, parents: List<String>, body: String?) = mapOf("id" to id, "nodeId" to "c",
        "parents" to parents, "value" to body?.let { value + ("content" to it) })
    val a = row("8bf0d50603a6884c0fdb88fa7a683647467ef883c8050acfb2bdb8b53696e512", listOf(), value["content"] as String)
    val root = ContentChecks.decode(a)
    val sourced = ContentChecks.decode(a + mapOf("originDeviceName" to "书房 PC", "createdAt" to 1234L))
    check(sourced.id == root.id && sourced.value == root.value)
    check(sourced.originDeviceName == "书房 PC" && sourced.createdAt == 1234L)
    check(ContentChecks.decode(a + ("originDeviceName" to "a/b")).originDeviceName == null)
    val b = ContentChecks.decode(row("12208d72ad2cac1459051c77dbb045516cb97b2c3463640e418f21e45a72d6ff", listOf(root.id), "更新"))
    val c = ContentChecks.decode(row("7ff0853dda9857265468cd131152c0993bdb4d03bca159bfd99bb2682622b113", listOf(root.id), "分叉"))
    val d = ContentChecks.decode(row("fff2b4a59c99b7a8781da7e261b36af12ff2f1275e92778e8b08df40e71d423c", listOf(b.id,c.id), "合并"))
    val deleted = ContentChecks.decode(row("a55a8daeaddd6ae64b37446d1c26b447cba051e07121b55754c44d0a20db85bf", listOf(b.id), null))
    val asset = ContentChecks.decode(row("f5ee4f30f2503535b8f5d7c2ab3764ccdd8966348b4653e984f771c88b1c0e4c", listOf(b.id), "![[asset:test]]"))
    fun rejected(run: () -> Unit) = check(runCatching(run).exceptionOrNull() is IllegalStateException)
    fun plan(rows: List<ContentChecks.Version>, card: Map<*, *> = value, base: String? = root.id) =
        ContentChecks.plan(rows, mapOf("c" to card), if (base == null) emptyMap<String,String>() else mapOf("c" to base)).single()
    check(!plan(listOf(root), base = null).update)
    check(plan(listOf(b, root)).update)
    check(plan(listOf(d,c,root,b)).head == d)
    // 终点看似普通正文，未确认的中间版本可能曾删除卡片或引用附件。
    val restored = ContentChecks.decode(row("f6cf5d9f3eadedcef0178bf6d88e17b791bc4b313aba5962334e668799ea5f70", listOf(deleted.id).sorted(), "恢复"))
    rejected { plan(listOf(root, b, deleted, restored)) }
    val stripped = ContentChecks.decode(row("289068434de2088187b5b6b5b7483c8e6f851f184521266b8cca812a5271c436", listOf(asset.id).sorted(), "恢复"))
    rejected { plan(listOf(root, b, asset, stripped)) }
    val restoredBranch = ContentChecks.decode(row("77514e8339d68fa89ab401ecce0835fcc73a8e74813dd52071a6e60c37b22613", listOf(deleted.id, c.id).sorted(), "恢复"))
    rejected { plan(listOf(root, b, deleted, c, restoredBranch)) }
    check(!plan(listOf(d, c, root, b), d.value!!, d.id).update)
    check(plan(listOf(d, c, root, b), b.value!!, b.id).update)
    rejected { plan(listOf(d, c, root, b), value + ("answer" to "本机改答")) }
    check(!plan(listOf(b,root), b.value, b.id).update)
    rejected { plan(listOf(b,root), base = null) }
    rejected { plan(listOf(b,root), value + ("answer" to "手机")) }
    rejected { plan(listOf(b,root), value + ("parentId" to "移动")) }
    rejected { plan(listOf(root), base = b.id) }
    rejected { plan(listOf(root,b,c)) }
    rejected { plan(listOf(root,b,deleted)) }
    rejected { plan(listOf(root,b,asset)) }
    rejected { plan(listOf(b)) }
    rejected { plan(listOf(root,root)) }
    rejected { plan(listOf(b,root.copy(node = "other"))) }
    rejected { ContentChecks.decode(a - "value") }
    rejected { ContentChecks.decode(a + ("value" to value + ("title" to "篡改"))) }
    rejected { ContentChecks.decode(a + ("value" to value + ("todoStart" to true))) }
    rejected { ContentChecks.decode(a + ("createdAt" to -1)) }
    rejected { plan(listOf(root,b), value + ("readingPointsProtected" to true)) }
    rejected { plan(listOf(root,b), value + ("readingPoints" to listOf(1))) }
    rejected { plan(listOf(root,b), value + ("tags" to listOf("hold"))) }
    // 重复引用、跨卡共用和带宽度的图片使用同一份缓存。
    val imageId = "a".repeat(64)
    val otherId = "b".repeat(64)
    val linked = value + mapOf("content" to "![[asset:$imageId|360]]", "answer" to "![[asset:$imageId]]")
    val more = linked + ("answer" to "![[asset:$otherId]]")
    val first = root.copy(value = linked)
    val second = b.copy(node = "other", parents = emptyList(), value = more)
    val linkedCards = mapOf("c" to linked, "other" to more)
    val reads = mutableListOf<String>()
    fun collect(rows: List<ContentChecks.Version>, cards: Map<String, Map<*, *>>) =
        ContentChecks.plan(rows, cards, emptyMap<String, String>(), ensureAsset = { reads.add(it) })
    rejected { plan(listOf(first), linked, null) }
    rejected { collect(listOf(first, second), linkedCards + ("other" to value)) }
    rejected { collect(listOf(first), mapOf("c" to value)) }
    for (bad in listOf("![[asset:bad]]", "![[asset:$imageId]] asset:missing", "![[asset:$imageId")) {
        val broken = linked + ("answer" to bad)
        rejected { collect(listOf(first.copy(value = broken)), mapOf("c" to broken)) }
    }
    check(reads.isEmpty())
    rejected { ContentChecks.plan(listOf(first, second), linkedCards, emptyMap<String, String>(), ensureAsset = { error("附件缺失") }) }
    check(collect(listOf(first, second), linkedCards).none { it.update || it.insert })
    check(reads == listOf(imageId, otherId))
    // 共同版本之后新增附件，重复拉取不重复改文，本机编辑或缺件时不推进。
    val addedMedia = b.copy(value = linked)
    fun receiveMedia(card: Map<*, *>, data: Map<*, *> = linked) =
        ContentChecks.plan(listOf(root, addedMedia.copy(value = data)), mapOf("c" to card),
            mapOf("c" to root.id), ensureAsset = { reads.add(it) }).single()
    reads.clear()
    rejected { receiveMedia(value + ("content" to "本机编辑")) }
    rejected { receiveMedia(value + ("readingPointsProtected" to true)) }
    rejected { receiveMedia(value, linked + ("answer" to "asset:broken")) }
    check(reads.isEmpty())
    check(receiveMedia(value).update && reads == listOf(imageId))
    rejected { ContentChecks.plan(listOf(root, addedMedia), mapOf("c" to value),
        mapOf("c" to root.id), ensureAsset = { error("下载中断") }) }
    fun changeLinked(next: Map<*, *>) = ContentChecks.plan(listOf(first,b.copy(value = next)),
        mapOf("c" to linked), mapOf("c" to first.id), ensureAsset = { reads.add(it) }).single()
    check(changeLinked(more).update)
    rejected { changeLinked(value) }
    rejected { changeLinked(value + ("answer" to "![[asset:$otherId]]")) }
    // 初始排程有独立校验值，正文版本号不随凭据存在与否变化。
    val origin = mapOf("sort" to 4, "pending" to 3, "read" to 1.25, "paused" to false, "later" to 2)
    val seed = mapOf("origin" to origin, "due" to 1700000000000L,
        "checksum" to "e50f8c09ad5ad72557772dba1bd98622684faeeb173bed312412d661926e323c")
    fun seeded(data: Map<String, Any>) = ContentChecks.decode(a + ("value" to value + ("todoStart" to data)))
    val withSeed = seeded(seed)
    check(withSeed.id == root.id)
    check(!plan(listOf(withSeed), value + ("readingDueAt" to 1800000000000L)).update)
    rejected { seeded(seed + ("due" to 1700000000001L)) }
    rejected { seeded(seed + ("checksum" to root.id)) }
    rejected { seeded(seed + ("origin" to origin + ("read" to 1.5))) }
    rejected { seeded(seed + ("origin" to origin + ("pending" to 0))) }
    rejected { seeded(seed + ("origin" to origin + ("paused" to true))) }
    rejected { seeded(seed + ("origin" to origin + ("unknown" to 1))) }
    rejected { seeded(seed - "origin") }
    val folder = value + mapOf("kind" to "folder", "parentId" to null, "content" to "", "answer" to "")
    val f = ContentChecks.Version("folder", "f", listOf(), folder)
    val local = mapOf("f" to folder, "c" to value)
    val bases = mapOf("c" to root.id, "f" to f.id)
    val fresh = ContentChecks.Version("new", "n", listOf(), value + mapOf("kind" to "topic", "todoStart" to seed))
    fun add(v: ContentChecks.Version) = ContentChecks.plan(listOf(v, root, f), local, bases)
    check(add(fresh).single { it.insert }.head == fresh)
    for (bad in listOf("kind" to "cloze", "parentId" to "missing", "parentId" to "c",
        "content" to "asset:1", "todoStart" to null)) {
        rejected { add(fresh.copy(value = fresh.value!!.mapKeys { it.key.toString() } + bad)) }
    }
    rejected { ContentChecks.plan(listOf(fresh, root, f), local, bases - "c") }
    rejected { ContentChecks.plan(listOf(fresh, root, f), local, bases + ("n" to fresh.id)) }
    rejected { ContentChecks.plan(listOf(fresh, f), local, bases) }
    val original = value + mapOf("kind" to "topic", "todoStart" to seed)
    val mediaCard = fresh.copy(value = original + ("content" to "![[asset:$imageId]]"))
    reads.clear()
    check(ContentChecks.plan(listOf(mediaCard, root, f), local, bases, ensureAsset = { reads.add(it) }).single { it.insert }.head == mediaCard)
    check(reads == listOf(imageId))
    val middle = fresh.copy(id = "mid", parents = listOf(fresh.id), value = original + ("title" to "第二版"))
    val latest = middle.copy(id = "last", parents = listOf(middle.id), value = original +
        mapOf("content" to "最终正文", "todoStart" to seed + ("checksum" to "另一个版本的凭据")))
    fun history(previous: ContentChecks.Version) =
        ContentChecks.plan(listOf(latest, f, previous, root, fresh), local, bases)
    check(history(middle).single { it.insert }.head == latest)
    rejected { history(middle.copy(value = null)) }
    rejected { history(middle.copy(value = original - "todoStart")) }
    for (bad in listOf("parentId" to "other", "priority" to 4, "answer" to "asset:old",
        "kind" to "cloze", "position" to 3, "todoStart" to seed + ("due" to 0),
        "todoStart" to seed + ("origin" to origin + ("read" to 3)))) {
        rejected { history(middle.copy(value = original + bad)) }
    }
    val branch = middle.copy(id = "side")
    rejected { ContentChecks.plan(listOf(root, f, fresh, middle, branch,
        latest.copy(parents = listOf(middle.id, branch.id))), local, bases) }
    fun dir(id: String, parent: String?) = ContentChecks.Version("dir-$id", id, listOf(),
        folder + ("parentId" to parent))
    val outer = dir("outer", null)
    val inner = dir("inner", "outer")
    val nested = fresh.copy(value = original + ("parentId" to "inner"))
    fun tree(vararg rows: ContentChecks.Version) = ContentChecks.plan(listOf(root, f, *rows), local, bases)
    check(tree(nested, inner, outer).count { it.insert } == 3)
    check(tree(dir("child", "f")).single { it.insert }.head.node == "child")
    rejected { tree(inner) }
    rejected { tree(inner, dir("outer", "inner")) }
    rejected { tree(dir("self", "self")) }
    rejected { tree(dir("bad", "c")) }
    for (bad in listOf("title" to " ", "content" to "正文", "answer" to "答")) {
        rejected { tree(outer.copy(value = folder + bad)) }
    }
    val renamed = outer.copy(id = "renamed", parents = listOf(outer.id), value = folder + ("title" to "新名称"))
    check(tree(renamed, outer).single { it.insert }.head == renamed)
    rejected { tree(renamed, outer.copy(value = null)) }
    rejected { tree(renamed, outer.copy(value = folder + ("parentId" to "f"))) }
    val rename = f.copy(id = "first", parents = listOf(f.id), value = folder + ("title" to "新目录"))
    val finalName = rename.copy(id = "final", parents = listOf(rename.id), value = folder + ("title" to "最终目录"))
    fun renamePlan(version: ContentChecks.Version, title: String, confirmed: Map<String, String> = bases) =
        ContentChecks.plan(listOf(finalName, root, version, f), local + ("f" to folder + ("title" to title)), confirmed)
    check(renamePlan(rename, value["title"] as String).single { it.update }.head == finalName)
    check(renamePlan(rename, "最终目录").none { it.update })
    rejected { renamePlan(rename, "手机改名") }
    rejected { renamePlan(rename, value["title"] as String, bases - "f") }
    rejected { renamePlan(rename.copy(value = null), value["title"] as String) }
    rejected { renamePlan(rename.copy(value = folder + ("parentId" to "other")), "最终目录") }
    rejected { renamePlan(rename.copy(value = folder + ("position" to 2)), "最终目录") }
    val moved = f.copy(id = "moved", parents = listOf(f.id), value = folder + ("parentId" to "outer"))
    fun movePlan(row: ContentChecks.Version, here: Map<String, Any?> = folder, confirmed: Map<String,String> = bases) =
        ContentChecks.plan(listOf(row, root, outer, f), local + ("f" to here), confirmed)
    check(movePlan(moved).single { it.update }.head == moved)
    check(movePlan(moved, folder + ("parentId" to "outer")).none { it.update })
    rejected { movePlan(moved, folder + ("parentId" to "elsewhere")) }
    rejected { movePlan(moved, folder + ("title" to "手机编辑")) }
    rejected { movePlan(moved, confirmed = bases - "f") }
    rejected { movePlan(moved.copy(value = folder + ("parentId" to "c"))) }
    rejected { movePlan(moved.copy(value = folder + ("parentId" to "missing"))) }
    val sorted = moved.copy(value = folder + ("position" to 2))
    check(movePlan(sorted).single { it.update }.head == sorted)
    check(movePlan(sorted, folder + ("position" to 2)).none { it.update })
    rejected { movePlan(sorted, folder + ("position" to 3)) }
    rejected { movePlan(sorted, folder + ("title" to "本机")) }
    val both = moved.copy(value = folder + mapOf("parentId" to "outer", "position" to 2))
    check(movePlan(both).single { it.update }.head == both)
    rejected { movePlan(both, folder + ("position" to 2)) }
    rejected { ContentChecks.plan(listOf(root, f, moved, dir("outer", "f")), local, bases) }
    val back = f.copy(id = "back", parents = listOf(moved.id))
    val again = moved.copy(id = "again", parents = listOf(back.id))
    rejected { ContentChecks.plan(listOf(f, moved, back, again, root, outer), local, bases) }
    val defaultId = "folder:unfiled"
    val defaultFolder = f.copy(id = "default", node = defaultId)
    rejected {
        ContentChecks.plan(listOf(defaultFolder, moved.copy(node = defaultId, parents = listOf(defaultFolder.id)), outer, root, f),
            local + (defaultId to folder), bases + (defaultId to defaultFolder.id))
    }
    fun child(id: String, parent: String) = fresh.copy(id = "version-$id", node = id,
        value = original + ("parentId" to parent))
    val childA = child("childA", "c")
    val childB = child("childB", "childA")
    val family = listOf(childB, childA, withSeed, f)
    val home = local + ("c" to (value + ("folderId" to "f")))
    val detached = home + ("c" to (home.getValue("c") + ("anchor" to mapOf("quote" to "旧选区", "prefix" to "", "suffix" to ""))))
    check(ContentChecks.plan(listOf(withSeed, f), detached, bases, restored = true).none { it.update })
    val deletedRoot = ContentChecks.Version("deleted-root", "gone", emptyList(), null)
    fun filtered(head: ContentChecks.Version, known: Set<String>) = ContentChecks.plan(
        family + head, home, bases, restored = true, localTrash = known)
    check(filtered(deletedRoot, setOf("gone")).size == family.size)
    rejected { filtered(deletedRoot, emptySet()) }
    rejected { filtered(deletedRoot.copy(node = "c"), setOf("c")) }
    rejected { filtered(deletedRoot.copy(parents = listOf("missing")), setOf("gone")) }
    rejected { ContentChecks.plan(family + deletedRoot + child("dangling", "gone"), home, bases,
        restored = true, localTrash = setOf("gone")) }
    val inserts = ContentChecks.plan(family, home, bases, restored = true).filter { it.insert }
    check(inserts.size == 2 && inserts.all { it.folderId == "f" })
    rejected { ContentChecks.plan(family, home, bases) }
    rejected { ContentChecks.plan(family, local, bases, restored = true) }
    rejected { ContentChecks.plan(family, home, bases - "c", restored = true) }
    fun restore(vararg cards: ContentChecks.Version) =
        ContentChecks.restorePlans(listOf(f, withSeed, *cards)) { error("unexpected attachment") }
    rejected { restore(childB) }
    rejected { restore(child("x", "x")) }
    rejected { restore(child("x", "y"), child("y", "x")) }
    rejected { restore(dir("nested", "c")) }
    val deep = (1..5000).map { child("row$it", if (it == 1) "c" else "row${it-1}") }
    val deepPlans = restore(*deep.reversed().toTypedArray())
    check(deepPlans.size == 5002 && deepPlans.all { it.folderId == if (it.head.node == "f") null else "f" })
    println("PASS nested todo cards, reversed deep chain, cycle, missing parent and local folder protection")
    println("PASS content, todoStart, folder moves and conflict protection")
}
