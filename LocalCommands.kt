package com.amine.app.mind

import com.amine.app.assistant.ArabicText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** أمر هاتف مفهوم محلياً: جملة تُنطق + أوامر ينفذها PhoneActions (نفس صيغة أوامر النموذج). */
data class LocalPlan(val say: String, val actions: List<JsonObject>)

/**
 * أوامر الهاتف الشائعة التي يفهمها أمين وحده، فتعمل بلا إنترنت وبلا أي ذكاء خارجي وفورياً:
 * منبه، مؤقت، صفحات الإعدادات، أزرار النظام، الخرائط، الاتصال برقم.
 * لا يخمّن: إن لم يفهم الأمر بوضوح يرجع null فيمر الطلب للذكاء المتاح.
 */
object LocalCommands {

    private val HOURS: Map<String, Int> = mapOf(
        "واحده" to 1, "الواحده" to 1, "اثنين" to 2, "اثنتين" to 2, "الثانيه" to 2, "ثلاثه" to 3, "ثلاث" to 3, "الثالثه" to 3,
        "اربعه" to 4, "اربع" to 4, "الرابعه" to 4, "خمسه" to 5, "خمس" to 5, "الخامسه" to 5, "سته" to 6, "ست" to 6, "السادسه" to 6,
        "سبعه" to 7, "سبع" to 7, "السابعه" to 7, "ثمانيه" to 8, "ثماني" to 8, "الثامنه" to 8, "تسعه" to 9, "تسع" to 9, "التاسعه" to 9,
        "عشره" to 10, "عشر" to 10, "العاشره" to 10
    )

    private val NUMBERS: Map<String, Int> = mapOf(
        "واحد" to 1, "واحده" to 1, "اثنين" to 2, "اثنتين" to 2, "ثلاث" to 3, "ثلاثه" to 3, "اربع" to 4, "اربعه" to 4, "خمس" to 5, "خمسه" to 5,
        "ست" to 6, "سته" to 6, "سبع" to 7, "سبعه" to 7, "ثمان" to 8, "ثماني" to 8, "ثمانيه" to 8, "تسع" to 9, "تسعه" to 9, "عشر" to 10, "عشره" to 10,
        "عشرين" to 20, "ثلاثين" to 30, "اربعين" to 40, "خمسين" to 50, "ستين" to 60
    )

    private fun act(builder: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject = buildJsonObject(builder)

    fun parse(command: String, nowHour: Int, nowMinute: Int): LocalPlan? {
        val text = MindText.asciiDigits(command)
        val norm = ArabicText.normalize(text)
        val tokens = norm.split(' ').filter { it.isNotEmpty() }
        if (tokens.isEmpty() || tokens.size > 14) return null
        return timer(text, tokens)
            ?: alarm(text, tokens, nowHour, nowMinute)
            ?: system(tokens)
            ?: settings(tokens)
            ?: maps(tokens)
            ?: dial(text, tokens)
    }

    // ───────────────────────── المؤقت ─────────────────────────

    private val TIMER_WORDS = setOf("مؤقت", "موقت", "عداد", "تايمر", "timer", "مؤقتا")
    private val REMIND_AFTER = setOf("نبهني", "ذكرني", "نبهيني", "ذكريني", "نبه")

    private fun timer(text: String, tokens: List<String>): LocalPlan? {
        val hasTimerWord = tokens.any { it in TIMER_WORDS }
        val hasRemind = tokens.any { it in REMIND_AFTER } && "بعد" in tokens
        if (!hasTimerWord && !hasRemind) return null
        if (tokens.any { it == "منبه" || it == "الساعه" && !hasTimerWord }) return null
        val seconds = durationSeconds(tokens) ?: return null
        if (seconds < 1 || seconds > 24 * 3600) return null
        val label = ""
        return LocalPlan(
            "ضبطت مؤقتاً لمدة ${spokenDuration(seconds)}.",
            listOf(act { put("type", "set_timer"); put("seconds", seconds); put("label", label) })
        )
    }

    /** يقرأ «5 دقائق»، «خمس دقائق»، «نصف ساعة»، «ساعة ونصف»، «ربع ساعة»، «ساعتين». */
    internal fun durationSeconds(tokens: List<String>): Int? {
        var total = 0
        var found = false
        var i = 0
        while (i < tokens.size) {
            val t = tokens[i]
            when {
                t == "نصف" && tokens.getOrNull(i + 1) == "ساعه" -> { total += 1800; found = true; i += 2; continue }
                t == "ربع" && tokens.getOrNull(i + 1) == "ساعه" -> { total += 900; found = true; i += 2; continue }
                t == "ثلث" && tokens.getOrNull(i + 1) == "ساعه" -> { total += 1200; found = true; i += 2; continue }
                t == "ساعتين" -> { total += 7200; found = true }
                t == "دقيقتين" -> { total += 120; found = true }
                t == "ثانيتين" -> { total += 2; found = true }
                (t == "ساعه") && !(i > 0 && (tokens[i - 1].toIntOrNull() != null || tokens[i - 1] in NUMBERS)) -> {
                    total += 3600; found = true
                    // «ساعة ونصف»
                    if (tokens.getOrNull(i + 1) == "ونصف") { total += 1800; i++ }
                }
                else -> {
                    val (n, used) = number(tokens, i)
                    if (n != null) {
                        val unit = tokens.getOrNull(i + used)
                        val mult = when (unit) {
                            "ثانيه", "ثواني", "ثانية", "ثوان" -> 1
                            "دقيقه", "دقائق", "دقايق", "دقيقة" -> 60
                            "ساعه", "ساعات" -> 3600
                            else -> 0
                        }
                        if (mult > 0) { total += n * mult; found = true; i += used + 1; continue }
                    }
                }
            }
            i++
        }
        return if (found) total else null
    }

    /** رقم رقمي أو بالكلمات (مع «خمس عشرة» = 15). يرجع الرقم وعدد الكلمات المستهلكة. */
    internal fun number(tokens: List<String>, i: Int): Pair<Int?, Int> {
        val t = tokens.getOrNull(i) ?: return null to 0
        t.toIntOrNull()?.let { return it to 1 }
        val base = NUMBERS[t] ?: return null to 0
        val next = tokens.getOrNull(i + 1)
        if (base in 3..9 && (next == "عشره" || next == "عشر")) return (base + 10) to 2
        if (base == 1 && (next == "عشره" || next == "عشر")) return 11 to 2
        if (base == 2 && (next == "عشره" || next == "عشر")) return 12 to 2
        return base to 1
    }

    private fun spokenDuration(seconds: Int): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        val parts = ArrayList<String>()
        if (h > 0) parts += if (h == 1) "ساعة" else if (h == 2) "ساعتين" else "$h ساعات"
        if (m > 0) parts += if (m == 1) "دقيقة" else if (m == 2) "دقيقتين" else "$m دقيقة"
        if (s > 0) parts += "$s ثانية"
        return parts.joinToString(" و")
    }

    // ───────────────────────── المنبه ─────────────────────────

    private val ALARM_WORDS = setOf("منبه", "المنبه", "alarm", "صحيني", "ايقظني", "صحني", "نبهني")
    private val WAKE_VERBS = setOf("صحيني", "ايقظني", "صحني")
    private val PM_WORDS = setOf("مساء", "عصرا", "ليلا", "مغربا", "عشاء")
    private val AM_WORDS = setOf("صباحا", "فجرا", "الفجر", "صبحا")

    private fun alarm(text: String, tokens: List<String>, nowH: Int, nowM: Int): LocalPlan? {
        if (tokens.none { it in ALARM_WORDS }) return null
        if ("بعد" in tokens && tokens.any { it in setOf("دقيقه", "دقائق", "دقايق", "ساعه", "ساعات", "نصف", "ربع") }) return null // مؤقت لا منبه
        val (h, m) = readClock(text, tokens) ?: return null
        val wake = tokens.any { it in WAKE_VERBS }
        var hour = h
        val hasPm = tokens.any { it in PM_WORDS }
        val hasAm = tokens.any { it in AM_WORDS }
        val noon = tokens.contains("ظهرا")
        if (h in 1..12) {
            when {
                hasPm -> if (h < 12) hour = h + 12
                hasAm -> if (h == 12) hour = 0
                noon -> if (h < 6) hour = h + 12 else if (h == 12) hour = 12
                wake -> if (h == 12) hour = 0
                else -> {
                    // دون تحديد صباح/مساء: أقرب وقت قادم.
                    val am = (h % 12) * 60 + m
                    val pm = am + 12 * 60
                    val now = nowH * 60 + nowM
                    val dAm = ((am - now) % 1440 + 1440) % 1440
                    val dPm = ((pm - now) % 1440 + 1440) % 1440
                    hour = if (dAm <= dPm) (am / 60) else (pm / 60) % 24
                }
            }
        }
        if (hour !in 0..23 || m !in 0..59) return null
        val label = ""
        return LocalPlan(
            "ضبطت المنبه على الساعة ${spokenClock(hour, m)}.",
            listOf(act { put("type", "set_alarm"); put("hour", hour); put("minute", m); put("label", label) })
        )
    }

    /** يقرأ الوقت من «7:30» أو «الساعة 7» أو «السابعة والنصف» أو «الثامنة إلا ربع». */
    internal fun readClock(text: String, tokens: List<String>): Pair<Int, Int>? {
        Regex("(\\d{1,2})\\s*[:.]\\s*(\\d{2})").find(text)?.let { m ->
            val h = m.groupValues[1].toInt(); val mm = m.groupValues[2].toInt()
            if (h in 0..24 && mm in 0..59) return (h % 24) to mm
        }
        var hour: Int? = null
        var idx = -1
        for (i in tokens.indices) {
            val t = tokens[i]
            val next = tokens.getOrNull(i + 1)
            if (t == "الحاديه" && (next == "عشره" || next == "عشر")) { hour = 11; idx = i + 1; break }
            if (t == "الثانيه" && (next == "عشره" || next == "عشر")) { hour = 12; idx = i + 1; break }
            if ((t == "الساعه") && next?.toIntOrNull() != null) { hour = next.toInt(); idx = i + 1; break }
            if (t == "الساعه" && next != null && HOURS.containsKey(next)) { hour = HOURS[next]; idx = i + 1; break }
            if (t.toIntOrNull() != null && t.length <= 2 && (tokens.getOrNull(i - 1) == "الساعه" || tokens.getOrNull(i - 1) == "على")) { hour = t.toInt(); idx = i; break }
            if (t.startsWith("ال") && HOURS.containsKey(t)) { hour = HOURS[t]; idx = i; break }
        }
        val h = hour ?: return null
        var minute = 0
        val rest = tokens.drop(idx + 1)
        when {
            rest.any { it == "ونصف" || it == "والنصف" } -> minute = 30
            rest.any { it == "وربع" || it == "والربع" } -> minute = 15
            rest.any { it == "وثلث" || it == "والثلث" } -> minute = 20
            rest.size >= 2 && rest[0] == "الا" && rest[1] == "ربع" -> { minute = 45; return (if (h == 1) 12 else h - 1) to minute }
            rest.size >= 2 && rest[0] == "الا" && rest[1] == "ثلث" -> { minute = 40; return (if (h == 1) 12 else h - 1) to minute }
            else -> {
                // «و 10 دقائق» أو «وعشر دقائق»
                for (j in rest.indices) {
                    val r = rest[j]
                    val digitMin = (if (r.startsWith("و") && r.length > 1) r.drop(1) else r).toIntOrNull()
                    if (digitMin != null && (rest.getOrNull(j + 1)?.startsWith("دقيق") == true || rest.getOrNull(j + 1)?.startsWith("دقائق") == true)) { minute = digitMin; break }
                    if (r == "و" && rest.getOrNull(j + 1)?.toIntOrNull() != null) { minute = rest[j + 1].toInt(); break }
                }
            }
        }
        return h to minute
    }

    private fun spokenClock(hour: Int, minute: Int): String {
        val h12 = if (hour % 12 == 0) 12 else hour % 12
        val period = when {
            hour < 4 -> "ليلاً"
            hour < 12 -> "صباحاً"
            hour == 12 -> "ظهراً"
            hour < 18 -> "عصراً"
            else -> "مساءً"
        }
        val mm = if (minute == 0) "" else ":" + minute.toString().padStart(2, '0')
        return "$h12$mm $period"
    }

    // ───────────────────────── أزرار النظام والإعدادات ─────────────────────────

    private fun system(tokens: List<String>): LocalPlan? {
        val joined = " " + tokens.joinToString(" ") + " "
        fun sys(action: String, say: String) = LocalPlan(say, listOf(act { put("type", "system"); put("action", action) }))
        return when {
            joined.contains(" لقطه شاشه ") || joined.contains(" لقطة الشاشه ") || joined.contains(" صور الشاشه ") || joined.contains(" سكرين شوت ") ->
                sys("screenshot", "ألتقط الشاشة.")
            joined.contains(" الاعدادات السريعه ") -> sys("quick_settings", "فتحت الإعدادات السريعة.")
            (joined.contains(" الاشعارات ") || joined.contains(" الاشعار ")) &&
                tokens.any { it in setOf("افتح", "اسدل", "انزل", "اظهر", "اعرض", "افتحي") } -> sys("notifications", "فتحت الإشعارات.")
            joined.contains(" التطبيقات الاخيره ") || joined.contains(" المهام الاخيره ") || joined.contains(" التطبيقات المفتوحه ") ->
                sys("recents", "فتحت التطبيقات الأخيرة.")
            (joined.contains(" اقفل الشاشه ") || joined.contains(" قفل الشاشه ") || joined.contains(" اطفئ الشاشه ") || joined.contains(" اطفي الشاشه ")) ->
                sys("lock", "أقفلت الشاشة.")
            else -> null
        }
    }

    private val SETTINGS_PAGES: List<Pair<List<String>, Pair<String, String>>> = listOf(
        listOf("واي فاي", "وايفاي", "wifi", "الواي فاي", "الوايفاي") to ("wifi" to "الواي فاي"),
        listOf("بلوتوث", "البلوتوث", "bluetooth") to ("bluetooth" to "البلوتوث"),
        listOf("وضع الطيران", "الطيران") to ("airplane" to "وضع الطيران"),
        listOf("السطوع", "الشاشه", "العرض") to ("display" to "الشاشة"),
        listOf("الصوت", "الاصوات", "الرنين") to ("sound" to "الصوت"),
        listOf("البطاريه", "الشحن") to ("battery" to "البطارية"),
        listOf("الموقع", "gps", "تحديد الموقع") to ("location" to "الموقع"),
        listOf("التطبيقات") to ("apps" to "التطبيقات")
    )

    private fun settings(tokens: List<String>): LocalPlan? {
        val joined = " " + tokens.joinToString(" ") + " "
        val wantsSettings = tokens.any { it == "اعدادات" || it == "الاعدادات" }
        val verbs = tokens.any { it in setOf("افتح", "شغل", "اطفئ", "اطفي", "فعل", "عطل", "اوقف", "افتحي", "ادخل") }
        if (!wantsSettings && !verbs) return null
        for ((keys, page) in SETTINGS_PAGES) {
            if (keys.any { joined.contains(" " + ArabicText.normalize(it) + " ") }) {
                // «افتح التطبيقات» وحدها قد تعني فتح تطبيق؛ لا نلتقطها إلا مع كلمة إعدادات.
                if (page.first == "apps" && !wantsSettings) continue
                if (page.first == "display" && !wantsSettings && !verbs) continue
                if (!wantsSettings && page.first in setOf("display", "sound") ) continue
                return LocalPlan(
                    "فتحت صفحة ${page.second} في الإعدادات. التبديل يتم بلمسة منك.",
                    listOf(act { put("type", "open_settings"); put("page", page.first) })
                )
            }
        }
        if (wantsSettings && tokens.size <= 3) {
            return LocalPlan("فتحت الإعدادات.", listOf(act { put("type", "open_settings"); put("page", "main") }))
        }
        return null
    }

    // ───────────────────────── الخرائط والاتصال ─────────────────────────

    private val MAP_STARTS = listOf(
        listOf("خذني", "الي"), listOf("اوصلني", "الي"), listOf("وصلني", "الي"), listOf("طريق", "الي"), listOf("الطريق", "الي"),
        listOf("اذهب", "الي"), listOf("كيف", "اصل", "الي"), listOf("افتح", "الخريطه", "علي"), listOf("وجهني", "الي"), listOf("خرائط")
    )

    private fun maps(tokens: List<String>): LocalPlan? {
        for (start in MAP_STARTS) {
            if (tokens.size > start.size && tokens.take(start.size) == start) {
                val place = tokens.drop(start.size).joinToString(" ").trim()
                if (place.length < 2) return null
                return LocalPlan("أفتح الخرائط على $place.", listOf(act { put("type", "open_maps"); put("query", place) }))
            }
        }
        return null
    }

    private fun dial(text: String, tokens: List<String>): LocalPlan? {
        if (tokens.firstOrNull() != "اتصل" && tokens.firstOrNull() != "كلم" && tokens.firstOrNull() != "اتصلي") return null
        val digits = Regex("\\+?\\d[\\d\\s-]{5,}\\d").find(text)?.value?.replace(Regex("[\\s-]"), "") ?: return null
        if (digits.length < 6) return null
        return LocalPlan("جهزت الاتصال بالرقم. اضغط زر الاتصال بنفسك.", listOf(act { put("type", "dial"); put("number", digits) }))
    }
}
