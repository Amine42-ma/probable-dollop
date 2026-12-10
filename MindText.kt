package com.amine.app.mind

import com.amine.app.assistant.ArabicText

/**
 * معالجة النص للبحث والفهم المحلي (عربي وإنجليزي): تطبيع، تجذيع خفيف، كلمات وقف،
 * واستخراج الجمل الأقرب للسؤال. كل شيء هنا يعمل على الهاتف دون إنترنت.
 */
object MindText {

    private val STOP_RAW = listOf(
        "من", "في", "على", "إلى", "الى", "عن", "ما", "ماذا", "هل", "لا", "نعم", "أن", "ان", "إن", "إنه", "انه", "إنها", "انها",
        "هو", "هي", "هم", "هذا", "هذه", "هذي", "ذلك", "تلك", "التي", "الذي", "الذين", "كان", "كانت", "يكون", "تكون",
        "كل", "بعض", "أو", "او", "ثم", "قد", "لقد", "كما", "لكن", "مع", "بين", "عند", "حتى", "إذا", "اذا", "أي", "اي",
        "أيضا", "ايضا", "كيف", "متى", "أين", "اين", "لماذا", "كم", "لي", "لك", "له", "لها", "لنا", "أنا", "انا", "أنت", "انت",
        "نحن", "يا", "أمين", "امين", "فقط", "جدا", "هناك", "هنا", "بعد", "قبل", "حول", "خلال", "منذ", "حيث", "لم", "لن",
        "ليس", "ليست", "غير", "بدون", "دون", "اللي", "شو", "ايش", "إيش", "وش", "فيه", "فيها", "ممكن", "أريد", "اريد",
        "ابي", "أبي", "ابغى", "أبغى", "عايز", "بدي", "لو", "سمحت", "فضلك", "الان", "الآن", "هو", "ذا",
        "the", "a", "an", "is", "are", "was", "were", "of", "to", "in", "on", "and", "or", "for", "with",
        "what", "who", "how", "when", "where", "why", "do", "does", "did", "i", "you", "it", "me", "my", "about", "tell"
    )

    /** كلمات الوقف بعد التطبيع (نفس تطبيع ArabicText حتى تتطابق «إلى» مع «الى» مع «الي»). */
    val STOP: Set<String> = STOP_RAW.map { ArabicText.normalize(it) }.toSet()

    private val TO_ASCII_DIGITS: Map<Char, Char> = buildMap {
        "٠١٢٣٤٥٦٧٨٩".forEachIndexed { i, c -> put(c, '0' + i) }
        "۰۱۲۳۴۵۶۷۸۹".forEachIndexed { i, c -> put(c, '0' + i) }
    }

    /** يحوّل الأرقام العربية-الهندية إلى 0-9 (لا يغيّر شيئاً آخر). */
    fun asciiDigits(s: String): String =
        if (s.none { it in TO_ASCII_DIGITS }) s else s.map { TO_ASCII_DIGITS[it] ?: it }.joinToString("")

    /** تجذيع خفيف: يزيل «ال» وسوابقها وأشهر اللواحق. متسق بين السؤال والنص فيكفي للبحث. */
    fun stem(word: String): String {
        var w = word
        if (w.isEmpty() || w[0].code < 0x0600) {
            // إنجليزي: جمع بسيط
            if (w.length > 3 && w.endsWith("s") && !w.endsWith("ss")) w = w.dropLast(1)
            return w
        }
        w = when {
            w.length > 5 && (w.startsWith("وال") || w.startsWith("بال") || w.startsWith("كال") || w.startsWith("فال")) -> w.substring(3)
            w.length > 4 && w.startsWith("لل") -> w.substring(2)
            w.length > 4 && w.startsWith("ال") -> w.substring(2)
            else -> w
        }
        for (suffix in SUFFIXES) {
            if (w.length - suffix.length >= 3 && w.endsWith(suffix)) {
                w = w.dropLast(suffix.length)
                break
            }
        }
        return w
    }

    private val SUFFIXES = listOf("ات", "ون", "ين", "ان", "ها", "هم", "هن", "نا", "كم", "ه", "ي")

    /** كلمات الجذوع المهمة فقط (بلا كلمات وقف) للبحث. */
    fun tokens(s: String): List<String> =
        ArabicText.normalize(asciiDigits(s)).split(' ')
            .filter { it.isNotEmpty() && it !in STOP }
            .map { stem(it) }
            .filter { it.length >= 2 && it !in STOP }

    /** كلمات المحتوى كما هي بعد التطبيع (بلا تجذيع) لاستعمالها في عبارات البحث على الإنترنت. */
    fun contentWords(s: String): List<String> =
        ArabicText.normalize(asciiDigits(s)).split(' ')
            .filter { it.length >= 2 && it !in STOP }

    private val QUESTION_STARTS = setOf(
        "ما", "ماذا", "من", "متي", "كم", "اين", "لماذا", "كيف", "هل", "اخبرني", "اشرح", "عرف", "حدثني", "ايش", "شو", "وش", "ليش", "متى", "علاش", "شنو"
    ).map { ArabicText.normalize(it) }.toSet()

    private val QUESTION_ACTIONS = setOf(
        "افتح", "شغل", "اتصل", "ارسل", "اكتب", "ابحث", "اضبط", "اطفي", "اغلق", "ارجع", "اضغط", "تذكر", "انس",
        "امسح", "صور", "سجل", "نبهني", "ذكرني", "منبه", "مؤقت", "واتساب"
    ).map { ArabicText.normalize(it) }.toSet()

    /** هل الجملة سؤال معرفة (لا أمر لتطبيق)؟ */
    fun isQuestion(command: String): Boolean {
        val tokens = ArabicText.normalize(command).split(' ').filter { it.isNotEmpty() }
        if (tokens.size < 2) return false
        val starts = tokens.first() in QUESTION_STARTS || command.trim().endsWith("؟") || command.trim().endsWith("?")
        return starts && tokens.none { it in QUESTION_ACTIONS }
    }

    private val SENTENCE_END = Regex("(?<=[.!?؟؛\\n])\\s+")

    /** يقطّع نصاً إلى جمل دون تغيير أي حرف فيها. */
    fun sentences(text: String): List<String> =
        text.split(SENTENCE_END).map { it.trim() }.filter { it.isNotEmpty() }

    /** أقرب [n] جمل من النص للاستعلام، بترتيبها الأصلي، وبطول لا يتجاوز [maxChars]. */
    fun bestSentences(text: String, query: String, n: Int, maxChars: Int): String {
        val q = tokens(query).toSet()
        val all = sentences(text).filter { it.length >= 12 }
        if (all.isEmpty()) return text.take(maxChars)
        val scored = all.mapIndexed { i, s ->
            val t = tokens(s).toSet()
            val hit = q.count { it in t }
            // الجملة الأولى (تعريف الموضوع غالباً) تأخذ أفضلية طفيفة.
            Triple(i, hit + if (i == 0) 0.5 else 0.0, s)
        }
        val picked = scored.sortedByDescending { it.second }.take(n).sortedBy { it.first }
        val out = StringBuilder()
        for ((_, _, s) in picked) {
            if (out.isNotEmpty()) out.append(' ')
            if (out.length + s.length > maxChars) {
                if (out.isEmpty()) out.append(s.take(maxChars))
                break
            }
            out.append(s)
        }
        return out.toString()
    }

    private val SECRETS = Regex(
        "(password|passcode|passwd|\\botp\\b|api[ _-]?key|token|secret|\\bpin\\b|cvv|iban" +
            "|كلمة\\s*(ال)?(مرور|سر)|رمز\\s*(ال)?(تحقق|دخول|سري)|رقم\\s*سري|بطاق|حساب\\s*بنك)",
        RegexOption.IGNORE_CASE
    )

    /** نص يبدو كلمة مرور أو رمز تحقق أو بيانات بطاقة: لا يُحفظ في أي جزء من الذاكرة. */
    fun looksSecret(text: String): Boolean = SECRETS.containsMatchIn(text) || LONG_DIGITS.containsMatchIn(asciiDigits(text))

    private val LONG_DIGITS = Regex("\\d[\\d\\s-]{11,}\\d")
}
