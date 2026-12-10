package com.amine.app.mind

import com.amine.app.assistant.ArabicText

/**
 * مهارات يؤديها أمين محلياً دون إنترنت ودون أي ذكاء خارجي، فلا يغادر كلامك هاتفك:
 *  1) ترتيب الأفكار: يعيد ترتيب جملك فقط، ولا يغيّر كلمة واحدة منها (يُتحقق من ذلك برمجياً).
 *  2) صانع البرومبتات: يبني برومبتاً منظماً من كلامك الحرفي وتفضيلاتك المحفوظة.
 */
object IdeaOrganizer {

    enum class Category(val title: String) {
        GOAL("الفكرة والهدف"),
        REQUIREMENT("المتطلبات والشروط"),
        STEP("الخطوات بالترتيب"),
        PROBLEM("المشاكل والأخطاء"),
        EXAMPLE("أمثلة"),
        QUESTION("أسئلة مفتوحة"),
        NOTE("ملاحظات وتفاصيل")
    }

    data class Section(val category: Category, val items: List<String>)
    data class Result(val sections: List<Section>, val count: Int, val lossless: Boolean)

    // علامات الانتقال التي نقطع عندها الكلام الطويل المُملى بلا ترقيم (تبقى العلامة في بداية الجملة التالية).
    private val MARKERS = setOf(
        "ثم", "بعدها", "بعدين", "كذلك", "ايضا", "لكن", "لازم", "يجب", "اريد", "ابغي", "ابي", "بدي", "نريد",
        "المشكله", "مثلا", "اخيرا", "اولا", "ثانيا", "ثالثا", "رابعا", "خامسا", "واخيرا", "اضف", "اضافه", "ضيف", "ممنوع", "ضروري"
    ).map { ArabicText.normalize(it) }.toSet()

    private const val LONG_SEGMENT_WORDS = 16
    private const val MIN_SEGMENT_WORDS = 4

    private val LIST_MARK = Regex("^(\\d+[.)\\-]?|[-•*–])$")

    /** يقطّع الكلام إلى جمل دون حذف أو تغيير أي كلمة. */
    fun segments(text: String): List<String> {
        val pieces = ArrayList<String>()
        for (line in text.replace("\r", "").split('\n')) {
            val l = line.trim()
            if (l.isEmpty()) continue
            l.split(Regex("(?<=[.!?؟؛])\\s+")).map { it.trim() }.filter { it.isNotEmpty() }.forEach { pieces += it }
        }
        // «1.» أو «-» وحدها تلتصق بما بعدها.
        val merged = ArrayList<String>()
        var carry = ""
        for (p in pieces) {
            if (LIST_MARK.matches(p)) { carry = if (carry.isEmpty()) p else "$carry $p"; continue }
            merged += if (carry.isEmpty()) p else "$carry $p"
            carry = ""
        }
        if (carry.isNotEmpty()) merged += carry
        // الجمل الطويلة بلا ترقيم (إملاء صوتي) تُقطع عند علامات الانتقال.
        return merged.flatMap { splitLong(it) }
    }

    private val CONNECTORS = setOf("ثم", "كذلك", "ايضا", "لكن", "بعدها", "بعدين").map { ArabicText.normalize(it) }.toSet()

    private fun stripAnd(w: String): String = if (w.length > 3 && w.startsWith("و")) w.drop(1) else w

    private fun splitLong(piece: String): List<String> {
        val words = piece.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size <= LONG_SEGMENT_WORDS) return listOf(piece)
        val norm = words.map { w ->
            val n = ArabicText.normalize(w)
            if (n.length > 3 && (n.startsWith("و") || n.startsWith("ف")) && n.drop(1) in MARKERS) n.drop(1) else n
        }
        val out = ArrayList<String>()
        var start = 0
        for (i in 1 until words.size) {
            val isMarker = norm[i] in MARKERS || (norm[i] == "بعد" && norm.getOrNull(i + 1) == "ذلك")
            if (isMarker && i - start >= MIN_SEGMENT_WORDS && words.size - i >= MIN_SEGMENT_WORDS) {
                // كلمة ربط (و«بعد ذلك»، «وكذلك»…) تسبق علامة القطع تنتقل معها إلى الجملة التالية.
                var cut = i
                if (cut - 2 > start && stripAnd(ArabicText.normalize(words[cut - 2])) == "بعد" && ArabicText.normalize(words[cut - 1]) == "ذلك") cut -= 2
                else if (cut - 1 > start && stripAnd(norm[cut - 1]) in CONNECTORS) cut -= 1
                out += words.subList(start, cut).joinToString(" ")
                start = cut
            }
        }
        out += words.subList(start, words.size).joinToString(" ")
        return out
    }

    /** كلمات الجملة بعد التطبيع مع صور بلا «ال» و«و» (لتلتقط «المشكلة» و«والمشكلة» بكلمة «مشكلة»). */
    private fun wordForms(norm: String): Set<String> {
        val out = HashSet<String>()
        for (w in norm.split(' ')) {
            if (w.isEmpty()) continue
            out += w
            var x = w
            if (x.length > 3 && x.startsWith("و")) { x = x.drop(1); out += x }
            if (x.length > 3 && x.startsWith("ال")) out += x.drop(2)
            if (x.length > 3 && x.startsWith("بال")) out += x.drop(3)
        }
        return out
    }

    private fun has(forms: Set<String>, padded: String, vararg phrases: String): Boolean = phrases.any { p ->
        val n = ArabicText.normalize(p)
        if (' ' in n) padded.contains(" $n ") else n in forms
    }

    private val STEP_STARTS = listOf(
        "اولا", "ثانيا", "ثالثا", "رابعا", "خامسا", "سادسا", "اخيرا", "واخيرا", "ثم", "بعدها", "وبعدها", "بعد ذلك", "وبعد ذلك",
        "بعدين", "الخطوه", "اول شيء", "اول خطوه", "في البدايه", "اولا"
    ).map { ArabicText.normalize(it) }

    private val QUESTION_WORDS = setOf("هل", "كيف", "لماذا", "متي", "اين", "كم", "ماذا", "ليش", "شلون", "وين").map { ArabicText.normalize(it) }.toSet()

    fun classify(segment: String, index: Int): Category {
        val norm = ArabicText.normalize(segment)
        val padded = " $norm "
        val forms = wordForms(norm)
        val first = norm.split(' ').firstOrNull().orEmpty()
        val trimmed = segment.trim()
        if (trimmed.endsWith("؟") || trimmed.endsWith("?") || first in QUESTION_WORDS || norm.startsWith("ما هو") || norm.startsWith("ما هي")) {
            return Category.QUESTION
        }
        if (Regex("^\\d+[.)\\-]").containsMatchIn(trimmed) || STEP_STARTS.any { norm == it || norm.startsWith("$it ") }) {
            return Category.STEP
        }
        if (has(forms, padded, "يجب", "لازم", "ضروري", "لابد", "لا بد", "شرط", "ينبغي", "مطلوب", "ممنوع", "must")) return Category.REQUIREMENT
        if (has(forms, padded, "مشكله", "مشاكل", "خطا", "اخطاء", "لا يعمل", "لا تعمل", "ما يشتغل", "ما تشتغل", "لا يشتغل", "بطيء", "بطي", "يتعطل", "تعطل",
                "يتوقف", "فشل", "ايرور", "error", "bug", "crash", "يعلق", "لا يظهر", "خربان", "غلط", "بطيئه", "بطيئ", "بطئ", "بطيئا")) return Category.PROBLEM
        if (has(forms, padded, "مثلا", "مثال", "على سبيل المثال")) return Category.EXAMPLE
        val goalWords = has(forms, padded, "اريد", "ابغي", "ابي", "نريد", "بدي", "عايز", "هدف", "فكره", "مشروع", "اعمل", "ابني", "انشئ", "هدفي", "فكرتي")
        if (goalWords && (index <= 1 || has(forms, padded, "هدفي", "فكرتي", "الهدف", "الفكره", "المشروع"))) return Category.GOAL
        if (goalWords || has(forms, padded, "اضف", "اضافه", "ضيف", "اجعل", "خلي", "اجعلها", "اجعله")) return Category.REQUIREMENT
        return Category.NOTE
    }

    /** يجمع المتشابه في مجموعات متجاورة مع بقاء أول ظهور هو الترتيب (إلا الخطوات فتبقى كما قيلت). */
    private fun cluster(items: List<String>): List<String> {
        if (items.size < 3) return items
        val sets = items.map { MindText.tokens(it).toSet() }
        val groups = ArrayList<MutableList<Int>>()
        for (i in items.indices) {
            val g = groups.firstOrNull { grp ->
                grp.any { j ->
                    val shared = sets[i].intersect(sets[j]).size
                    val union = sets[i].union(sets[j]).size.coerceAtLeast(1)
                    shared >= 2 || (shared >= 1 && shared.toDouble() / union >= 0.34)
                }
            }
            if (g != null) g += i else groups += mutableListOf(i)
        }
        return groups.flatMap { grp -> grp.map { items[it] } }
    }

    fun organize(text: String): Result {
        val segs = segments(text)
        val byCat = LinkedHashMap<Category, MutableList<String>>()
        segs.forEachIndexed { i, s -> byCat.getOrPut(classify(s, i)) { ArrayList() } += s }
        val sections = Category.values().mapNotNull { c ->
            val items = byCat[c] ?: return@mapNotNull null
            Section(c, if (c == Category.STEP) items else cluster(items))
        }
        val ok = isLossless(text, sections)
        // إن أخلّ الترتيب بأي كلمة لسبب غير متوقع نرجع كلامك كما هو في قسم واحد: لا نغيّر شيئاً أبداً.
        val safe = if (ok) sections else listOf(Section(Category.NOTE, segs.ifEmpty { listOf(text.trim()) }))
        return Result(safe, segs.size, ok)
    }

    /** هل ما في الأقسام هو بالضبط كلمات النص الأصلي (بنفس عددها) دون زيادة أو نقص؟ */
    fun isLossless(original: String, sections: List<Section>): Boolean {
        fun words(s: String) = s.split(Regex("\\s+")).filter { it.isNotEmpty() }.sorted()
        return words(original) == words(sections.flatMap { it.items }.joinToString(" "))
    }

    fun render(result: Result): String = buildString {
        appendLine("أفكارك مرتبة — ${result.count} جملة، لم تتغير أي كلمة من كلامك (أُعيد ترتيبه فقط)")
        for (s in result.sections) {
            appendLine()
            appendLine("■ ${s.category.title}")
            s.items.forEachIndexed { i, item -> appendLine("${i + 1}. $item") }
        }
    }.trimEnd()
}

enum class PromptApp(val label: String) {
    GENERIC("ذكاء اصطناعي"), CLAUDE("Claude"), CHATGPT("ChatGPT"), GEMINI("Gemini"), DEEPSEEK("DeepSeek")
}

enum class PromptKind { CODE, WRITING, IMAGE, ANALYSIS, GENERAL }

object PromptBuilder {

    fun detectApp(words: List<String>): PromptApp = when {
        words.any { it == "كلود" || it == "claude" || it == "كلاود" } -> PromptApp.CLAUDE
        words.any { it == "جيميني" || it == "gemini" || it == "جيمناي" || it == "جمني" } -> PromptApp.GEMINI
        words.any { it == "chatgpt" || it == "جيبيتي" } || containsSeq(words, "شات", "جي", "بي", "تي") ||
            containsSeq(words, "جي", "بي", "تي") -> PromptApp.CHATGPT
        words.any { it == "deepseek" } || containsSeq(words, "ديب", "سيك") -> PromptApp.DEEPSEEK
        else -> PromptApp.GENERIC
    }

    private fun containsSeq(words: List<String>, vararg seq: String): Boolean {
        if (words.size < seq.size) return false
        for (i in 0..words.size - seq.size) {
            if (seq.indices.all { words[i + it] == seq[it] }) return true
        }
        return false
    }

    /** كلمات اسم التطبيق (تُحذف من نص البرومبت لأنها ليست من المحتوى). */
    val APP_WORDS: Set<String> = setOf(
        "كلود", "claude", "كلاود", "جيميني", "gemini", "جيمناي", "جمني", "chatgpt", "جيبيتي", "شات", "جي", "بي", "تي", "deepseek", "ديب", "سيك"
    )

    fun detectKind(text: String): PromptKind {
        val padded = " " + ArabicText.normalize(text) + " "
        fun any(vararg w: String) = w.any { padded.contains(" " + ArabicText.normalize(it) + " ") || padded.contains(" " + ArabicText.normalize(it)) }
        return when {
            any("كود", "برمج", "لعبه", "موقع", "تطبيق", "سكربت", "برنامج", "html", "python", "جافا", "اصلح", "اصلاح", "api", "كوتلن", "دالة") -> PromptKind.CODE
            any("صوره", "صور", "ارسم", "رسم", "لوجو", "شعار", "تصميم", "بوستر", "midjourney") -> PromptKind.IMAGE
            any("حلل", "تحليل", "قارن", "مقارنه", "لخص", "تلخيص", "ابحث", "بحث", "شرح", "اشرح", "دراسه") -> PromptKind.ANALYSIS
            any("اكتب", "مقال", "قصه", "رساله", "نص", "ترجم", "ترجمه", "منشور", "خطبه", "قصيده", "بريد") -> PromptKind.WRITING
            else -> PromptKind.GENERAL
        }
    }

    private fun role(kind: PromptKind): String = when (kind) {
        PromptKind.CODE -> "أنت مهندس برمجيات خبير، تبني مشاريع كاملة تعمل من أول تشغيل وتكتب كوداً نظيفاً ومنظماً."
        PromptKind.WRITING -> "أنت كاتب محترف بأسلوب بشري طبيعي، تلتزم بما طُلب منك ولا تحشو ولا تكرر."
        PromptKind.IMAGE -> "أنت خبير في كتابة أوصاف الصور لمولّدات الصور بالذكاء الاصطناعي، تحوّل الفكرة إلى وصف دقيق غني بالتفاصيل البصرية."
        PromptKind.ANALYSIS -> "أنت محلل دقيق يفصل الحقائق عن الاستنتاجات ويقول بصراحة ما لا يعرفه."
        PromptKind.GENERAL -> "أنت مساعد خبير ودقيق، تنفذ ما طُلب منك بالضبط."
    }

    private fun outputFormat(kind: PromptKind): String = when (kind) {
        PromptKind.CODE ->
            "ابدأ بفقرة من ثلاثة أسطر تلخص فهمك للمطلوب، ثم اكتب الكود كاملاً وجاهزاً للتشغيل في كتلة كود واحدة دون اختصار ودون عبارات مثل «بقية الكود هنا»، " +
                "ثم اكتب سطرين عن طريقة التشغيل. إن نقصك شيء فاذكر الافتراض الذي اعتمدته وأكمل ولا تتوقف."
        PromptKind.WRITING -> "أعطني النص النهائي وحده، بلا مقدمة ولا تعليق بعده، وبالطول المناسب للطلب."
        PromptKind.IMAGE ->
            "أعطني (1) وصفاً إنجليزياً احترافياً في فقرة واحدة يشمل: الموضوع، الأسلوب الفني، الإضاءة، الألوان، زاوية الكاميرا، الجودة؛ " +
                "(2) سطراً قصيراً بما يجب تجنبه (negative prompt)."
        PromptKind.ANALYSIS -> "ابدأ بالخلاصة في سطرين، ثم التفاصيل في نقاط مرتبة، ثم ما لا تستطيع تأكيده، دون اختلاق مصادر أو أرقام."
        PromptKind.GENERAL -> "ابدأ بالجواب المباشر ثم التفاصيل في نقاط مرتبة، بلا حشو."
    }

    /**
     * يبني البرومبت. كلام المستخدم يُنقل حرفياً في الأقسام (لا نعيد صياغته)،
     * وتُضاف أقسام جاهزة (الدور وشكل المخرجات) وتفضيلاته المحفوظة.
     */
    fun build(raw: String, app: PromptApp, preferences: List<String>): String {
        val organized = IdeaOrganizer.organize(raw)
        fun items(c: IdeaOrganizer.Category) = organized.sections.firstOrNull { it.category == c }?.items.orEmpty()
        val goal = items(IdeaOrganizer.Category.GOAL)
        val steps = items(IdeaOrganizer.Category.STEP)
        val reqs = items(IdeaOrganizer.Category.REQUIREMENT)
        val problems = items(IdeaOrganizer.Category.PROBLEM)
        val examples = items(IdeaOrganizer.Category.EXAMPLE)
        val questions = items(IdeaOrganizer.Category.QUESTION)
        val notes = items(IdeaOrganizer.Category.NOTE)
        val kind = detectKind(raw)
        val task = goal.ifEmpty { notes.take(2).ifEmpty { listOf(raw.trim()) } }
        val context = if (goal.isEmpty()) notes.drop(2) else notes

        val sections = ArrayList<Pair<String, String>>()
        sections += "الدور" to role(kind)
        if (context.isNotEmpty()) sections += "السياق والتفاصيل" to context.joinToString("\n") { "- $it" }
        sections += "المهمة" to task.joinToString("\n")
        if (reqs.isNotEmpty()) sections += "المتطلبات" to reqs.joinToString("\n") { "- $it" }
        if (steps.isNotEmpty()) sections += "الخطوات بالترتيب المطلوب" to steps.mapIndexed { i, s -> "${i + 1}. $s" }.joinToString("\n")
        if (examples.isNotEmpty()) sections += "أمثلة من كلامي" to examples.joinToString("\n") { "- $it" }
        if (problems.isNotEmpty()) sections += "مشاكل يجب تفاديها أو حلها" to problems.joinToString("\n") { "- $it" }
        if (preferences.isNotEmpty()) sections += "تفضيلاتي (التزم بها)" to preferences.joinToString("\n") { "- $it" }
        if (questions.isNotEmpty()) sections += "أسئلة أريد جواباً عنها" to questions.joinToString("\n") { "- $it" }
        sections += "شكل المخرجات" to outputFormat(kind)

        return if (app == PromptApp.CLAUDE) {
            val tags = mapOf(
                "الدور" to "role", "السياق والتفاصيل" to "context", "المهمة" to "task", "المتطلبات" to "requirements",
                "الخطوات بالترتيب المطلوب" to "steps", "أمثلة من كلامي" to "examples", "مشاكل يجب تفاديها أو حلها" to "avoid",
                "تفضيلاتي (التزم بها)" to "preferences", "أسئلة أريد جواباً عنها" to "questions", "شكل المخرجات" to "output_format"
            )
            sections.joinToString("\n\n") { (title, body) ->
                val tag = tags[title] ?: "section"
                "<$tag>\n$body\n</$tag>"
            }
        } else {
            sections.joinToString("\n\n") { (title, body) -> "## $title\n$body" }
        }
    }
}
