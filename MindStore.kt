package com.amine.app.mind

import com.amine.app.assistant.ArabicText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.UUID
import kotlin.math.pow

/** حقيقة أو تفضيل قاله المستخدم (أو استنتجه أمين ووُسم derived). تُحفظ للأبد ما لم يطلب المستخدم نسيانها. */
data class Fact(val id: String, val text: String, val kind: String, val created: Long, val updated: Long)

/** معرفة من الإنترنت (ويكيبيديا، أخبار) أو نص كتبه أمين لك (kind = written). */
data class KnowledgeDoc(
    val id: String,
    val title: String,
    val text: String,
    val source: String,
    val kind: String,
    val topic: String,
    val fetched: Long
)

/** حديث أو مهمة جرت بينك وبين أمين. kind: qa (سؤال وجواب) أو task (أمر). */
data class Episode(
    val id: String,
    val ts: Long,
    val user: String,
    val reply: String,
    val actions: List<String>,
    val ok: Boolean,
    val kind: String
)

/** اهتمام يُستنتج من أسئلتك: يتناقص وزنه مع الزمن إن توقفت عنه. key يبدأ بـ p: (عبارة) أو t: (كلمة). */
data class Interest(
    val key: String,
    val label: String,
    val weight: Double,
    val last: Long,
    val count: Int,
    val learnedAt: Long = 0L,
    val news: Boolean = false
)

/** مهمة مؤجلة حتى يتوفر الإنترنت: learn (تعلّم موضوعاً) أو write (اكتب نصاً). */
data class MindTask(val id: String, val kind: String, val payload: String, val created: Long, val attempts: Int = 0)

data class MindStats(
    val facts: Int,
    val docs: Int,
    val episodes: Int,
    val interests: Int,
    val tasks: Int,
    val docChars: Long
)

enum class AddResult { ADDED, DUPLICATE, REJECTED }

data class FactHit(val fact: Fact, val coverage: Double, val score: Double)
data class EpisodeHit(val episode: Episode, val coverage: Double, val score: Double)
data class DocHit(val doc: KnowledgeDoc, val excerpt: String, val coverage: Double, val score: Double)

data class ImportResult(val facts: Int, val episodes: Int, val docs: Int, val interests: Int)

/**
 * ذاكرة أمين الدائمة على الهاتف. ملفات JSON-lines داخل مجلد التطبيق الخاص:
 * facts / docs / episodes / tasks (إضافة فقط حين يمكن) وinterests.json.
 *
 * ما تقوله لأمين (الحقائق) وما جرى بينكما (الأحاديث) لا يُحذف إلا بطلبك.
 * معرفة الإنترنت لها سقف حجم؛ إن امتلأ يُحذف أقلها فائدة وأقدمها (الأخبار أولاً)، ولا تُحذف نصوصك المكتوبة.
 */
class MindStore(private val dir: File, private val clock: () -> Long = { System.currentTimeMillis() }) {

    private val lock = Any()
    private val factsFile = File(dir, "facts.jsonl")
    private val docsFile = File(dir, "docs.jsonl")
    private val episodesFile = File(dir, "episodes.jsonl")
    private val tasksFile = File(dir, "tasks.jsonl")
    private val interestsFile = File(dir, "interests.json")

    private val facts = ArrayList<Fact>()
    private val docs = LinkedHashMap<String, KnowledgeDoc>()
    private val episodes = ArrayList<Episode>()
    private val interests = LinkedHashMap<String, Interest>()
    private val tasks = ArrayList<MindTask>()
    private var docChars = 0L

    private var factIndex: Bm25Index? = null
    private var docIndex: Bm25Index? = null
    private var episodeIndex: Bm25Index? = null
    private var chunkText: Map<String, String> = emptyMap()
    private var chunkDoc: Map<String, String> = emptyMap()

    init {
        dir.mkdirs()
        load()
    }

    // ───────────────────────── تحميل وحفظ ─────────────────────────

    private fun readLines(file: File): List<JsonObject> {
        if (!file.exists()) return emptyList()
        val out = ArrayList<JsonObject>()
        file.forEachLine { line ->
            if (line.isNotBlank()) {
                runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull()?.let { out += it }
            }
        }
        return out
    }

    private fun writeAtomic(file: File, lines: List<String>) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(if (lines.isEmpty()) "" else lines.joinToString("\n", postfix = "\n"))
        if (!tmp.renameTo(file)) {
            file.delete()
            tmp.renameTo(file)
        }
    }

    private fun load() {
        synchronized(lock) {
            readLines(factsFile).mapNotNullTo(facts) { it.toFact() }
            readLines(docsFile).forEach { o ->
                o.toDoc()?.let { docs[it.id] = it; docChars += it.text.length }
            }
            val eps = readLines(episodesFile).mapNotNull { it.toEpisode() }
            episodes.addAll(if (eps.size > MAX_EPISODES_IN_MEMORY) eps.takeLast(MAX_EPISODES_IN_MEMORY) else eps)
            readLines(tasksFile).mapNotNullTo(tasks) { it.toTask() }
            if (interestsFile.exists()) {
                runCatching {
                    (Json.parseToJsonElement(interestsFile.readText()) as? JsonArray)
                        ?.mapNotNull { (it as? JsonObject)?.toInterest() }
                        ?.forEach { interests[it.key] = it }
                }
            }
        }
    }

    private fun saveInterests() {
        val arr = JsonArray(interests.values.map { it.toJson() })
        writeAtomic(interestsFile, listOf(arr.toString()))
    }

    private fun saveTasks() = writeAtomic(tasksFile, tasks.map { it.toJson().toString() })
    private fun saveFacts() = writeAtomic(factsFile, facts.map { it.toJson().toString() })
    private fun saveDocs() = writeAtomic(docsFile, docs.values.map { it.toJson().toString() })

    private fun newId(): String = UUID.randomUUID().toString().replace("-", "").take(12)

    // ───────────────────────── الحقائق ─────────────────────────

    /** يحفظ حقيقة. يرفض ما يشبه كلمة مرور أو رقم بطاقة، ولا يكرر المحفوظ. */
    fun addFact(text: String, kind: String = "fact"): AddResult = synchronized(lock) {
        val clean = text.replace(Regex("\\s+"), " ").trim().take(MAX_FACT_CHARS)
        if (clean.length < 3 || MindText.looksSecret(clean)) return AddResult.REJECTED
        val key = ArabicText.normalize(clean)
        if (facts.any { ArabicText.normalize(it.text) == key }) return AddResult.DUPLICATE
        val now = clock()
        val fact = Fact(newId(), clean, kind, now, now)
        facts += fact
        factsFile.appendText(fact.toJson().toString() + "\n")
        factIndex = null
        AddResult.ADDED
    }

    fun allFacts(kind: String? = null): List<Fact> = synchronized(lock) {
        if (kind == null) facts.toList() else facts.filter { it.kind == kind }
    }

    /** يستبدل حقيقة مشتقة (kind = derived) بنص جديد، أو يضيفها إن لم توجد. */
    fun setDerived(prefix: String, text: String) = synchronized(lock) {
        val keep = facts.filterNot { it.kind == "derived" && it.text.startsWith(prefix) }
        val changed = keep.size != facts.size
        facts.clear()
        facts.addAll(keep)
        val now = clock()
        facts += Fact(newId(), text.take(MAX_FACT_CHARS), "derived", now, now)
        factIndex = null
        if (changed) saveFacts() else factsFile.appendText(facts.last().toJson().toString() + "\n")
    }

    /** ينسى الحقائق والأحاديث التي تحتوي العبارة. يرجع عدد ما نُسي. */
    fun forget(needle: String): Int = synchronized(lock) {
        val key = ArabicText.normalize(needle)
        if (key.length < 2) return 0
        val keepFacts = facts.filterNot { ArabicText.normalize(it.text).contains(key) }
        val removedFacts = facts.size - keepFacts.size
        if (removedFacts > 0) {
            facts.clear(); facts.addAll(keepFacts); saveFacts(); factIndex = null
        }
        val keepEps = episodes.filterNot {
            ArabicText.normalize(it.user).contains(key) || ArabicText.normalize(it.reply).contains(key)
        }
        val removedEps = episodes.size - keepEps.size
        if (removedEps > 0) {
            // إعادة كتابة الملف كله (يشمل ما هو خارج الذاكرة) دون الأحاديث المنسية.
            val all = readLines(episodesFile).mapNotNull { it.toEpisode() }.filterNot {
                ArabicText.normalize(it.user).contains(key) || ArabicText.normalize(it.reply).contains(key)
            }
            writeAtomic(episodesFile, all.map { it.toJson().toString() })
            episodes.clear(); episodes.addAll(keepEps); episodeIndex = null
        }
        removedFacts + removedEps
    }

    // ───────────────────────── الأحاديث ─────────────────────────

    fun addEpisode(user: String, reply: String, actions: List<String>, ok: Boolean, kind: String): Boolean = synchronized(lock) {
        val u = user.replace(Regex("\\s+"), " ").trim().take(MAX_EPISODE_CHARS)
        val r = reply.replace(Regex("\\s+"), " ").trim().take(MAX_EPISODE_CHARS)
        if (u.isEmpty() || MindText.looksSecret(u) || MindText.looksSecret(r)) return false
        val last = episodes.lastOrNull()
        if (last != null && last.user == u && last.reply == r) return false
        val ep = Episode(newId(), clock(), u, r, actions.take(12), ok, kind)
        episodes += ep
        if (episodes.size > MAX_EPISODES_IN_MEMORY) episodes.removeAt(0)
        episodesFile.appendText(ep.toJson().toString() + "\n")
        episodeIndex = null
        true
    }

    fun recentEpisodes(n: Int): List<Episode> = synchronized(lock) { episodes.takeLast(n) }

    // ───────────────────────── المعرفة (ويب + نصوص أمين) ─────────────────────────

    /** يضيف أو يحدّث معرفة. المعرّف ثابت لنفس (النوع، المصدر، العنوان) فتتحدث الأخبار بدل أن تتراكم. */
    fun addDocs(list: List<KnowledgeDoc>): Int = synchronized(lock) {
        var added = 0
        var rewrite = false
        val appendOnly = ArrayList<KnowledgeDoc>()
        for (d in list) {
            val text = d.text.trim()
            if (text.length < 20 || MindText.looksSecret(d.title)) continue
            val doc = d.copy(text = text.take(MAX_DOC_CHARS))
            val old = docs[doc.id]
            if (old != null) {
                if (old.text == doc.text) continue
                docChars -= old.text.length
                rewrite = true
            } else {
                added++
                appendOnly += doc
            }
            docs[doc.id] = doc
            docChars += doc.text.length
        }
        if (rewrite || docChars > MAX_TOTAL_DOC_CHARS) {
            enforceDocCap()
            saveDocs()
        } else if (appendOnly.isNotEmpty()) {
            docsFile.appendText(appendOnly.joinToString("") { it.toJson().toString() + "\n" })
        }
        if (list.isNotEmpty()) docIndex = null
        added
    }

    private fun enforceDocCap() {
        if (docChars <= MAX_TOTAL_DOC_CHARS) return
        val now = clock()
        // أول من يُحذف: الأخبار القديمة، ثم الأقدم جلباً. نصوص أمين المكتوبة لك (written) لا تُحذف.
        val victims = docs.values.filter { it.kind != "written" }.sortedWith(
            compareBy<KnowledgeDoc>({ if (it.kind == "news" && now - it.fetched > NEWS_TTL_MS) 0 else 1 }, { it.fetched })
        )
        val target = (MAX_TOTAL_DOC_CHARS * 0.85).toLong()
        for (v in victims) {
            if (docChars <= target) break
            docs.remove(v.id)
            docChars -= v.text.length
        }
    }

    /** يحذف الأخبار الأقدم من 60 يوماً. */
    fun expireNews(): Int = synchronized(lock) {
        val now = clock()
        val old = docs.values.filter { it.kind == "news" && now - it.fetched > NEWS_TTL_MS }
        if (old.isEmpty()) return 0
        old.forEach { docs.remove(it.id); docChars -= it.text.length }
        saveDocs(); docIndex = null
        old.size
    }

    fun docCount(): Int = synchronized(lock) { docs.size }

    // ───────────────────────── الاهتمامات ─────────────────────────

    private fun decayed(i: Interest, now: Long): Double =
        i.weight * 0.5.pow((now - i.last).toDouble() / HALF_LIFE_MS)

    fun touchInterest(key: String, label: String, inc: Double, news: Boolean = false) =
        touchInterests(listOf(Triple(key, label, inc)), news)

    /** يحدّث عدة اهتمامات بكتابة واحدة للملف. كل عنصر: (المفتاح، الاسم، الزيادة). */
    fun touchInterests(entries: List<Triple<String, String, Double>>, news: Boolean = false) = synchronized(lock) {
        val now = clock()
        for ((key, label, inc) in entries) {
            val cur = interests[key]
            val w = (cur?.let { decayed(it, now) } ?: 0.0) + inc
            interests[key] = Interest(key, label, w, now, (cur?.count ?: 0) + 1, cur?.learnedAt ?: 0L, news || cur?.news == true)
        }
        if (interests.size > MAX_INTERESTS) {
            val keep = interests.values.sortedByDescending { decayed(it, now) }.take(MAX_INTERESTS - 100)
            interests.clear(); keep.forEach { interests[it.key] = it }
        }
        saveInterests()
    }

    /** أقوى الاهتمامات حالياً. [phrases] = true للعبارات (p:)، false للكلمات المفردة (t:). */
    fun topInterests(limit: Int, phrases: Boolean): List<Pair<Interest, Double>> = synchronized(lock) {
        val now = clock()
        interests.values.filter { it.key.startsWith(if (phrases) "p:" else "t:") }
            .map { it to decayed(it, now) }
            .sortedByDescending { it.second }
            .take(limit)
    }

    fun markLearned(key: String) = synchronized(lock) {
        interests[key]?.let { interests[key] = it.copy(learnedAt = clock()) ; saveInterests() }
        Unit
    }

    // ───────────────────────── المهام المؤجلة ─────────────────────────

    fun enqueue(kind: String, payload: String): Boolean = synchronized(lock) {
        if (tasks.any { it.kind == kind && it.payload == payload }) return false
        val t = MindTask(newId(), kind, payload, clock())
        tasks += t
        tasksFile.appendText(t.toJson().toString() + "\n")
        true
    }

    fun pendingTasks(kind: String? = null): List<MindTask> = synchronized(lock) {
        if (kind == null) tasks.toList() else tasks.filter { it.kind == kind }
    }

    fun completeTask(id: String) = synchronized(lock) {
        if (tasks.removeAll { it.id == id }) saveTasks()
        Unit
    }

    /** يزيد عدد محاولات المهمة، ويحذفها بعد 4 محاولات فاشلة حتى لا تتكرر للأبد. */
    fun failTask(id: String) = synchronized(lock) {
        val i = tasks.indexOfFirst { it.id == id }
        if (i >= 0) {
            val t = tasks[i]
            if (t.attempts + 1 >= MAX_TASK_ATTEMPTS) tasks.removeAt(i) else tasks[i] = t.copy(attempts = t.attempts + 1)
            saveTasks()
        }
        Unit
    }

    // ───────────────────────── البحث ─────────────────────────

    fun searchFacts(query: String, k: Int): List<FactHit> = synchronized(lock) {
        if (facts.isEmpty()) return emptyList()
        val index = factIndex ?: Bm25Index(facts.map { it.id }, facts.map { it.text }).also { factIndex = it }
        val byId = facts.associateBy { it.id }
        index.search(query, k).mapNotNull { h -> byId[h.id]?.let { FactHit(it, h.coverage, h.score) } }
    }

    fun searchEpisodes(query: String, k: Int, kind: String? = null): List<EpisodeHit> = synchronized(lock) {
        if (episodes.isEmpty()) return emptyList()
        val index = episodeIndex ?: Bm25Index(episodes.map { it.id }, episodes.map { it.user }).also { episodeIndex = it }
        val byId = episodes.associateBy { it.id }
        index.search(query, k * 3).mapNotNull { h -> byId[h.id]?.let { EpisodeHit(it, h.coverage, h.score) } }
            .filter { kind == null || it.episode.kind == kind }
            .take(k)
    }

    fun searchDocs(query: String, k: Int): List<DocHit> = synchronized(lock) {
        if (docs.isEmpty()) return emptyList()
        if (docIndex == null) buildDocIndex()
        val hits = docIndex!!.search(query, k * 4)
        val seen = HashSet<String>()
        val out = ArrayList<DocHit>()
        for (h in hits) {
            val docId = chunkDoc[h.id] ?: continue
            if (!seen.add(docId)) continue
            val doc = docs[docId] ?: continue
            out += DocHit(doc, chunkText[h.id].orEmpty(), h.coverage, h.score)
            if (out.size >= k) break
        }
        out
    }

    private fun buildDocIndex() {
        val ids = ArrayList<String>()
        val texts = ArrayList<String>()
        val cText = HashMap<String, String>()
        val cDoc = HashMap<String, String>()
        for (d in docs.values) {
            var i = 0
            for (c in chunk(d.text)) {
                val id = d.id + "#" + i++
                ids += id
                // العنوان يدخل في كل جزء ليجد البحث الموضوع باسمه.
                texts += d.title + " " + c
                cText[id] = c
                cDoc[id] = d.id
            }
        }
        chunkText = cText
        chunkDoc = cDoc
        docIndex = Bm25Index(ids, texts)
    }

    /** نص مرجعي كامل لوثيقة قريبة من الاستعلام (للكتابة الطويلة دون إنترنت). */
    fun docsForTopic(query: String, k: Int, maxChars: Int): List<KnowledgeDoc> = synchronized(lock) {
        searchDocs(query, k).filter { it.coverage >= 0.5 }.map { it.doc.copy(text = it.doc.text.take(maxChars)) }
    }

    private fun chunk(text: String): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        for (s in MindText.sentences(text)) {
            if (sb.isNotEmpty() && sb.length + s.length > CHUNK_CHARS) {
                out += sb.toString(); sb.setLength(0)
            }
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(s)
        }
        if (sb.isNotEmpty()) out += sb.toString()
        return out
    }

    // ───────────────────────── إحصاءات وتصدير ─────────────────────────

    fun stats(): MindStats = synchronized(lock) {
        MindStats(facts.size, docs.size, episodes.size, interests.size, tasks.size, docChars)
    }

    /** يمسح كل شيء. تُستعمل فقط من زر صريح مع تأكيد. */
    fun wipeAll() = synchronized(lock) {
        facts.clear(); docs.clear(); episodes.clear(); interests.clear(); tasks.clear(); docChars = 0
        factIndex = null; docIndex = null; episodeIndex = null
        listOf(factsFile, docsFile, episodesFile, tasksFile, interestsFile).forEach { it.delete() }
    }

    fun exportJson(includeDocs: Boolean): String = synchronized(lock) {
        val all = readLines(episodesFile).mapNotNull { it.toEpisode() }
        buildJsonObject {
            put("app", "amine-mind")
            put("version", 1)
            put("exported", clock())
            put("facts", JsonArray(facts.map { it.toJson() }))
            put("episodes", JsonArray(all.map { it.toJson() }))
            put("interests", JsonArray(interests.values.map { it.toJson() }))
            put("docs", JsonArray(docs.values.filter { includeDocs || it.kind == "written" }.map { it.toJson() }))
        }.toString()
    }

    /** يدمج نسخة احتياطية في الذاكرة الحالية دون حذف أو تكرار. يرجع null إن لم يكن الملف نسخة أمين. */
    fun importJson(text: String): ImportResult? = synchronized(lock) {
        val root = runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: return null
        if ((root["app"] as? JsonPrimitive)?.contentOrNull != "amine-mind") return null
        var f = 0
        (root["facts"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.toFact() }?.forEach {
            if (addFact(it.text, it.kind) == AddResult.ADDED) f++
        }
        var e = 0
        val have = (episodes.map { it.id } + readLines(episodesFile).mapNotNull { it.toEpisode()?.id }).toHashSet()
        (root["episodes"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.toEpisode() }?.forEach { ep ->
            if (have.add(ep.id) && !MindText.looksSecret(ep.user) && !MindText.looksSecret(ep.reply)) {
                episodes += ep
                if (episodes.size > MAX_EPISODES_IN_MEMORY) episodes.removeAt(0)
                episodesFile.appendText(ep.toJson().toString() + "\n")
                e++
            }
        }
        episodeIndex = null
        var i = 0
        (root["interests"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.toInterest() }?.forEach { imp ->
            val cur = interests[imp.key]
            if (cur == null || imp.weight > cur.weight) { interests[imp.key] = imp; i++ }
        }
        if (i > 0) saveInterests()
        val d = addDocs((root["docs"] as? JsonArray)?.mapNotNull { (it as? JsonObject)?.toDoc() }.orEmpty())
        ImportResult(f, e, d, i)
    }

    companion object {
        const val MAX_FACT_CHARS = 600
        const val MAX_EPISODE_CHARS = 700
        const val MAX_DOC_CHARS = 16_000
        const val MAX_TOTAL_DOC_CHARS = 12_000_000L
        const val MAX_EPISODES_IN_MEMORY = 20_000
        const val MAX_INTERESTS = 600
        const val MAX_TASK_ATTEMPTS = 4
        const val CHUNK_CHARS = 700
        const val NEWS_TTL_MS = 60L * 24 * 3600 * 1000
        const val HALF_LIFE_MS = 30.0 * 24 * 3600 * 1000

        /** معرّف ثابت للمعرفة: نفس المصدر والعنوان يعطيان نفس المعرّف. */
        fun docId(kind: String, source: String, title: String): String =
            UUID.nameUUIDFromBytes("$kind|$source|$title".toByteArray()).toString().replace("-", "").take(16)
    }
}

// ───────────────────────── ترميز JSON ─────────────────────────

private fun JsonObject.str(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
private fun JsonObject.lng(key: String): Long? = (this[key] as? JsonPrimitive)?.longOrNull
private fun JsonObject.dbl(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
private fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

private fun Fact.toJson(): JsonObject = buildJsonObject {
    put("id", id); put("text", text); put("kind", kind); put("created", created); put("updated", updated)
}

private fun JsonObject.toFact(): Fact? {
    val text = str("text") ?: return null
    return Fact(str("id") ?: UUID.randomUUID().toString().take(12), text, str("kind") ?: "fact", lng("created") ?: 0L, lng("updated") ?: 0L)
}

private fun KnowledgeDoc.toJson(): JsonObject = buildJsonObject {
    put("id", id); put("title", title); put("text", text); put("source", source)
    put("kind", kind); put("topic", topic); put("fetched", fetched)
}

private fun JsonObject.toDoc(): KnowledgeDoc? {
    val text = str("text") ?: return null
    val title = str("title") ?: return null
    val kind = str("kind") ?: "page"
    val source = str("source").orEmpty()
    return KnowledgeDoc(str("id") ?: MindStore.docId(kind, source, title), title, text, source, kind, str("topic").orEmpty(), lng("fetched") ?: 0L)
}

private fun Episode.toJson(): JsonObject = buildJsonObject {
    put("id", id); put("ts", ts); put("user", user); put("reply", reply)
    put("actions", JsonArray(actions.map { JsonPrimitive(it) }))
    put("ok", ok); put("kind", kind)
}

private fun JsonObject.toEpisode(): Episode? {
    val user = str("user") ?: return null
    return Episode(
        str("id") ?: UUID.randomUUID().toString().take(12), lng("ts") ?: 0L, user, str("reply").orEmpty(),
        (this["actions"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty(),
        bool("ok") ?: true, str("kind") ?: "task"
    )
}

private fun Interest.toJson(): JsonObject = buildJsonObject {
    put("key", key); put("label", label); put("weight", weight); put("last", last)
    put("count", count); put("learnedAt", learnedAt); put("news", news)
}

private fun JsonObject.toInterest(): Interest? {
    val key = str("key") ?: return null
    return Interest(key, str("label") ?: key.drop(2), dbl("weight") ?: 0.0, lng("last") ?: 0L, (lng("count") ?: 1L).toInt(), lng("learnedAt") ?: 0L, bool("news") ?: false)
}

private fun MindTask.toJson(): JsonObject = buildJsonObject {
    put("id", id); put("kind", kind); put("payload", payload); put("created", created); put("attempts", attempts)
}

private fun JsonObject.toTask(): MindTask? {
    val kind = str("kind") ?: return null
    return MindTask(str("id") ?: UUID.randomUUID().toString().take(12), kind, str("payload").orEmpty(), lng("created") ?: 0L, (lng("attempts") ?: 0L).toInt())
}

