package com.amine.app.assistant

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * v9.4 — المسار السريع: أوامر شائعة تُفهم على الهاتف نفسه في أجزاء من الثانية، دون أي ذكاء خارجي:
 *  - رسائل واتساب: «أرسل لأحمد مرحبا»، «ادخل للواتساب وصيفط لأمي راني جاي»، «اكتب لأحمد في واتساب: …»
 *  - البحث: «ابحث عن …»، «ابحث في يوتيوب عن …»، «شغل … في يوتيوب»، «ابحث في المتجر عن …»
 *
 * لا يخمّن أبداً: إن لم يكن الأمر واضحاً (اسم غير موجود في جهات الاتصال، رسالة يطلب صياغتها، مهمة متعددة الخطوات)
 * يرجع null فيمر الطلب للذكاء كما كان. قفل الإرسال يبقى في PhoneActions كما هو.
 */
object FastIntents {

    data class Fast(
        val say: String,
        val actions: List<JsonObject>,
        /** true: كتبنا رسالة واتساب دون إرسال، فننتظر «أرسل/نعم». */
        val awaitingSend: Boolean = false,
        /** true: أُرسلت (أو طُلب إرسالها). */
        val sends: Boolean = false
    )

    /** يُرجع عدد الكلمات الأولى التي تكوّن اسم جهة اتصال موجودة (أو غامضة)، أو null. تُمرَّر من PhoneActions. */
    fun interface ContactSplitter {
        fun leadingContactWords(words: List<String>): Int?
    }

    private val WHATSAPP = nset("واتساب", "الواتساب", "واتس", "الواتس", "وتساب", "الوتساب", "whatsapp", "واتسب", "الواتسب", "فواتساب", "فالواتساب", "بالواتساب", "بواتساب")
    private val SEND_VERBS = nset(
        "ارسل", "ارسلي", "ابعث", "ابعثي", "ابعت", "بعث", "رسل", "صيفط", "سيفط", "صيفطي", "send"
    )
    private val WRITE_VERBS = nset("اكتب", "اكتبي", "كتب", "write")
    private val OPEN_WORDS = nset("افتح", "افتحي", "ادخل", "دخل", "ادخلي", "روح", "اذهب", "open", "حل")
    private val TO_WORDS = nset("ل", "الى", "لـ", "عند", "to", "للي")
    private val MESSAGE_WORDS = nset("رساله", "رسالة", "مسج", "ميساج", "مساج", "message", "رسايل", "رسائل")
    private val IN_WORDS = nset("في", "على", "ف", "عبر", "ب", "فال", "من")
    private val TEXT_MARKERS = nset(
        "قل", "قول", "قله", "قلها", "قوله", "قولها", "قوليه", "قولي", "يقول", "تقول", "نصها", "مضمونها", "وقل", "وقول", "وقله", "وقلها", "وقولي"
    )
    private val TEXT_MARKER_OBJ = nset("له", "لها", "ليه", "ليها", "لهم", "فيها")
    private val SEND_TAIL = nset("وارسلها", "وارسله", "وابعثها", "وابعتها", "وصيفطها", "وسيفطها", "وارسل", "وابعث", "وصيفط", "ارسلها", "ابعثها", "صيفطها")

    /** إن بدأ «النص» بهذه الكلمات فالمستخدم يطلب صياغة رسالة لا نصاً حرفياً ← يمر للذكاء (الكاتب). */
    private val COMPOSE_HINTS = nset(
        "عن", "بخصوص", "حول", "يعتذر", "تعتذر", "اعتذر", "اعتذار", "يهنئ", "تهنئ", "تهنئه", "اهنئه", "اهنيه",
        "يشكر", "تشكر", "اشكره", "اشكرها", "يخبر", "تخبر", "اخبره", "اخبرها", "يطلب", "تطلب", "يسال", "تسال",
        "اساله", "اسالها", "يدعو", "تدعو", "ادعوه", "رسميه", "مهذبه", "لطيفه", "طويله", "قصيره", "جميله", "حلوه",
        "رومانسيه", "مؤثره", "احترافيه", "مناسبه", "فيها", "اكتبها", "صغها"
    )

    // ───── البحث ─────
    private val SEARCH_VERBS = nset("ابحث", "ابحثي", "بحث", "قلب", "قلبي", "دور", "دوري", "فتش", "فتشي", "search", "سيرش", "جد", "جيب")
    private val PLAY_VERBS = nset("شغل", "شغلي", "حط", "حطلي", "شغللي", "play")
    private val YOUTUBE = nset("يوتيوب", "اليوتيوب", "يوتوب", "اليوتوب", "youtube", "فيوتيوب", "باليوتيوب")
    private val GOOGLE = nset("جوجل", "قوقل", "غوغل", "google", "الانترنت", "النت", "انترنت", "الويب", "المتصفح", "كروم")
    private val STORE = nset("المتجر", "متجر", "بلاي", "ستور", "playstore")
    private val SEARCH_FILLER = nset(
        "عن", "على", "في", "ف", "ب", "لي", "ليا", "من", "فيديو", "فيديوهات", "مقطع", "مقاطع", "تطبيق", "و", "ال",
        "افتح", "ادخل", "دخل", "روح", "حول", "شي", "شيء", "بلاي", "ستور"
    )
    /** طلبات تحتاج رؤية الشاشة والضغط (أول فيديو…) ← للوكيل الذكي. */
    private val NEEDS_AGENT = nset("اول", "الاول", "ثاني", "الثاني", "اخر", "الاخير", "اضغط", "اختر", "انتقل", "ثم", "بعدين", "اعجب", "لايك", "تابع", "اشترك")

    /** الكلمات تُخزَّن بعد التطبيع نفسه الذي يمر به كلام المستخدم (ى←ي، ة←ه، أ←ا…). */
    private fun nset(vararg words: String): Set<String> =
        words.map { ArabicText.normalize(it) }.filter { it.isNotEmpty() }.toSet()

    private fun act(b: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject(b)

    private fun norm(w: String): String = ArabicText.normalize(w)

    fun parse(command: String, contacts: ContactSplitter): Fast? {
        val raw = command.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (raw.isEmpty() || raw.size > 60) return null
        // نحذف «يا أمين» من أول الجملة إن بقيت.
        var words = raw
        var n = words.map { norm(it) }
        while (n.isNotEmpty() && (n[0] in setOf("يا", "امين", "يامين") || n[0].isEmpty())) {
            words = words.drop(1); n = n.drop(1)
        }
        if (words.isEmpty()) return null
        return whatsapp(words, n, contacts) ?: search(words, n)
    }

    // ───────────────────────── واتساب ─────────────────────────

    private val OTHER_CHANNELS = nset("sms", "نصيه", "تلغرام", "تيليجرام", "ماسنجر", "ميسنجر", "ايميل", "بريد", "الايميل", "انستقرام", "انستغرام", "فيسبوك", "سناب")

    private fun isWa(t: String): Boolean =
        t in WHATSAPP || (t.length > 4 && t.drop(1) in WHATSAPP) || (t.startsWith("لل") && ("ال" + t.drop(2)) in WHATSAPP)

    /** «وارسل» ← «ارسل» إن كانت الكلمة بعد الواو فعلاً من المجموعة. */
    private fun verbIn(t: String, set: Set<String>): Boolean =
        t in set || (t.length > 3 && (t.startsWith("و") || t.startsWith("ف")) && t.drop(1) in set)

    private fun whatsapp(allWords: List<String>, allNorm: List<String>, contacts: ContactSplitter): Fast? {
        if (allNorm.any { it in OTHER_CHANNELS }) return null
        val mentionsWa = allNorm.any { isWa(it) }
        // المقدمة: «افتح واتساب و…» / «ادخل الى الواتساب و…» / «ادخل للواتساب…»
        var i = 0
        if (allNorm[0] in OPEN_WORDS) {
            var j = 1
            while (j < allNorm.size && (allNorm[j] in TO_WORDS || allNorm[j] in IN_WORDS)) j++
            if (j < allNorm.size && isWa(allNorm[j])) i = j + 1 else return null
        }
        if (i < allNorm.size && allNorm[i] == "و") i++
        if (i >= allNorm.size) return null
        val verb = allNorm[i]
        val isSend = verbIn(verb, SEND_VERBS)
        val isWrite = verbIn(verb, WRITE_VERBS)
        if (!isSend && !isWrite) return null
        if (!isSend && !mentionsWa) return null // «اكتب لأحمد قصة» ليست واتساب إلا إن ذُكر واتساب
        i++

        val rest = allWords.drop(i)
        val restN = allNorm.drop(i)
        var k = 0
        while (k < restN.size) {
            val t = restN[k]
            k += when {
                t in MESSAGE_WORDS || isWa(t) || t in TO_WORDS -> 1
                t in IN_WORDS && restN.getOrNull(k + 1)?.let { isWa(it) } == true -> 2
                else -> break
            }
        }
        if (k >= rest.size) return null

        // الاسم: حتى أربع كلمات، والكلمة الأولى قد تحمل اللام ملتصقة («لأحمد»، «للحاج»).
        val window = rest.subList(k, minOf(rest.size, k + 4)).map { it.trim(':', '،', ',', '.', '«', '»', '"', '؟', '?', '!') }
        if (window.isEmpty() || window[0].isEmpty()) return null
        if (norm(window[0]) in setOf("لي", "ليا", "نفسي", "انا", "لنا")) return null // «اكتب لي…» لنفسه
        var used: Int? = null
        var nameWords: List<String> = window
        for (first in lamVariants(window[0])) {
            val candidate = listOf(first) + window.drop(1)
            val got = contacts.leadingContactWords(candidate)
            if (got != null && got > 0) { used = got; nameWords = candidate; break }
        }
        if (used == null) return null // ليس اسماً في جهات الاتصال ← الذكاء يتولى (قد يسأل)
        val contact = nameWords.take(used).joinToString(" ")
        k += used

        val textWords = rest.drop(k).toMutableList()
        val textNorm = restN.drop(k).toMutableList()
        fun dropHead(count: Int) {
            repeat(count) { if (textWords.isNotEmpty()) { textWords.removeAt(0); textNorm.removeAt(0) } }
        }
        var changed = true
        while (changed && textNorm.isNotEmpty()) {
            changed = false
            val h = textNorm[0]
            when {
                isWa(h) || h in MESSAGE_WORDS || h == "و" -> { dropHead(1); changed = true }
                h in IN_WORDS && textNorm.getOrNull(1)?.let { isWa(it) } == true -> { dropHead(2); changed = true }
                h in TEXT_MARKERS -> {
                    dropHead(1)
                    if (textNorm.firstOrNull() in TEXT_MARKER_OBJ) dropHead(1)
                    changed = true
                }
            }
        }
        var sendTail = false
        if (textNorm.isNotEmpty() && textNorm.last() in SEND_TAIL) {
            sendTail = true
            textWords.removeAt(textWords.lastIndex); textNorm.removeAt(textNorm.lastIndex)
        }
        if (textNorm.isEmpty()) return null       // لم يقل ماذا يكتب ← الذكاء يسأله
        if (textNorm[0] in COMPOSE_HINTS) return null // يطلب صياغة ← الكاتب الذكي
        val text = textWords.joinToString(" ").trim().trimStart(':', '،', ',').trim()
        if (text.isBlank()) return null

        val send = isSend || sendTail
        val actions = ArrayList<JsonObject>()
        actions += act { put("type", "whatsapp_write"); put("contact", contact); put("text", text) }
        if (send) actions += act { put("type", "whatsapp_send") }
        return if (send) Fast("أرسل لـ$contact.", actions, sends = true)
        else Fast("كتبتها لـ$contact. أرسلها؟", actions, awaitingSend = true)
    }

    /** صيغ الكلمة الأولى للاسم: «لأحمد» ← «أحمد»، «للحاج» ← «الحاج»، ثم الكلمة كما هي («ليلى»). */
    internal fun lamVariants(w: String): List<String> {
        val out = LinkedHashSet<String>()
        if (w.startsWith("لـ") && w.length > 2) out += w.drop(2)
        if (w.startsWith("لل") && w.length >= 4) out += "ال" + w.drop(2)
        if (w.startsWith("ل") && w.length >= 3) out += w.drop(1)
        out += w
        return out.filter { it.isNotBlank() }
    }

    // ───────────────────────── البحث ─────────────────────────

    private fun enc(q: String): String = java.net.URLEncoder.encode(q, "UTF-8").replace("+", "%20")

    private fun search(words: List<String>, n: List<String>): Fast? {
        if (n.any { it in NEEDS_AGENT }) return null
        val firstVerb = n.indexOfFirst { verbIn(it, SEARCH_VERBS) || verbIn(it, PLAY_VERBS) }
        if (firstVerb < 0 || firstVerb > 4) return null
        val onYoutube = n.any { it in YOUTUBE }
        val onStore = n.any { it in STORE }
        val isSearch = verbIn(n[firstVerb], SEARCH_VERBS)
        if (!isSearch && !onYoutube) return null // «شغل …» وحدها قد تكون موسيقى أو إعداداً ← الذكاء
        // قبل الفعل لا يُسمح إلا بـ«افتح يوتيوب و…» وأمثالها، حتى لا نلتقط أسئلة عادية.
        val allowedBefore = OPEN_WORDS + YOUTUBE + GOOGLE + STORE + TO_WORDS + IN_WORDS + setOf("و")
        if (n.take(firstVerb).any { it !in allowedBefore }) return null

        val tail = (firstVerb + 1 until words.size).map { words[it] to n[it] }.toMutableList()
        while (tail.isNotEmpty() && (tail.first().second in SEARCH_FILLER || tail.first().second in YOUTUBE ||
                tail.first().second in GOOGLE || tail.first().second in STORE)) tail.removeAt(0)
        tail.removeAll { it.second in YOUTUBE || it.second in GOOGLE || it.second in STORE }
        while (tail.isNotEmpty() && (tail.last().second in IN_WORDS || tail.last().second in SEARCH_FILLER)) tail.removeAt(tail.lastIndex)
        val q = tail.joinToString(" ") { it.first }.trim()
        if (q.length < 2) return null
        return when {
            onYoutube -> Fast(
                "هذه نتائج «$q» في يوتيوب.",
                listOf(act {
                    put("type", "open_url")
                    put("url", "https://www.youtube.com/results?search_query=${enc(q)}")
                    put("package", "com.google.android.youtube")
                })
            )
            onStore -> Fast(
                "أبحث عن «$q» في المتجر.",
                listOf(act {
                    put("type", "open_url")
                    put("url", "https://play.google.com/store/search?q=${enc(q)}&c=apps")
                    put("package", "com.android.vending")
                })
            )
            else -> Fast("أبحث عن «$q».", listOf(act { put("type", "web_search"); put("query", q) }))
        }
    }
}
