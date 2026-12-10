package com.amine.app.mind

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** معلومة جُلبت من الإنترنت. kind: wiki أو news. */
data class WebDoc(val title: String, val text: String, val source: String, val kind: String, val lang: String)

/** مصدر معرفة من الإنترنت بلا أي مفتاح API. يُستبدل في الاختبارات بمصدر وهمي. */
interface WebSource {
    /** مقالات ويكيبيديا للاستعلام: أولها كاملاً (حتى ~8000 حرف)، وبقيتها مقدماتها. فارغ عند أي فشل. */
    fun wikipedia(lang: String, query: String, limit: Int = 3): List<WebDoc>

    /** عناوين أخبار حديثة (Google News RSS) كوثيقة واحدة. فارغ عند أي فشل. */
    fun news(query: String, lang: String = "ar"): List<WebDoc>
}

/**
 * تنفيذ حقيقي عبر HTTP. كل فشل (لا إنترنت، مهلة، رد غير مفهوم) يرجع قائمة فارغة دون استثناء،
 * فيستمر أمين بما يعرفه. الخصوصية: يُرسل نص الموضوع فقط، لا شيء آخر من هاتفك.
 */
class HttpWebSource(
    private val wikiBase: (String) -> String = { lang -> "https://$lang.wikipedia.org" },
    private val newsBase: String = "https://news.google.com",
    private val timeoutMs: Int = 8_000
) : WebSource {

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private fun get(url: String): String? = try {
        val c = java.net.URI(url).toURL().openConnection() as HttpURLConnection
        c.connectTimeout = timeoutMs
        c.readTimeout = timeoutMs
        c.requestMethod = "GET"
        c.setRequestProperty("User-Agent", "AmineApp/9.3 (Android assistant; offline-first memory)")
        c.setRequestProperty("Accept", "application/json, application/xml, text/xml, */*")
        try {
            if (c.responseCode in 200..299) {
                c.inputStream.use { s ->
                    val buf = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(8192)
                    while (true) {
                        val n = s.read(chunk)
                        if (n < 0) break
                        buf.write(chunk, 0, n)
                        if (buf.size() > MAX_BYTES) break
                    }
                    buf.toString("UTF-8")
                }
            } else null
        } finally {
            c.disconnect()
        }
    } catch (e: Exception) {
        null
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    override fun wikipedia(lang: String, query: String, limit: Int): List<WebDoc> {
        val q = query.trim().take(150)
        if (q.isBlank()) return emptyList()
        val base = wikiBase(lang)
        return try {
            // 1) أفضل العناوين للاستعلام.
            val search = get("$base/w/api.php?action=query&list=search&srsearch=${enc(q)}&srlimit=$limit&format=json&utf8=1")
                ?: return emptyList()
            val hits = (((json.parseToJsonElement(search) as? JsonObject)?.get("query") as? JsonObject)
                ?.get("search") as? JsonArray).orEmpty()
                .mapNotNull { ((it as? JsonObject)?.get("title") as? JsonPrimitive)?.contentOrNull }
            if (hits.isEmpty()) return emptyList()
            // 2) و3) معاً في نفس اللحظة (v9.4): مقدمات كل العناوين، ونص أفضل نتيجة كاملاً.
            val fullF = PARALLEL.submit(java.util.concurrent.Callable<String?> { extracts(base, listOf(hits.first()), intro = false)[hits.first()] })
            val intros = extracts(base, hits, intro = true)
            val full = runCatching { fullF.get(timeoutMs.toLong() + 1_000L, java.util.concurrent.TimeUnit.MILLISECONDS) }.getOrNull()
            hits.mapNotNull { title ->
                val text = (if (title == hits.first()) full?.takeIf { it.length > (intros[title]?.length ?: 0) } else null)
                    ?: intros[title]
                if (text.isNullOrBlank()) null
                else WebDoc(title, text.trim().take(MAX_WIKI_CHARS), "$base/wiki/${enc(title.replace(' ', '_'))}", "wiki", lang)
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun extracts(base: String, titles: List<String>, intro: Boolean): Map<String, String> {
        val joined = titles.joinToString("|") { it }
        val url = "$base/w/api.php?action=query&prop=extracts&explaintext=1&redirects=1&format=json&utf8=1" +
            (if (intro) "&exintro=1&exlimit=${titles.size}" else "") + "&titles=${enc(joined)}"
        val body = get(url) ?: return emptyMap()
        val pages = (((json.parseToJsonElement(body) as? JsonObject)?.get("query") as? JsonObject)
            ?.get("pages") as? JsonObject) ?: return emptyMap()
        val out = LinkedHashMap<String, String>()
        for (p in pages.values) {
            val o = p as? JsonObject ?: continue
            val title = (o["title"] as? JsonPrimitive)?.contentOrNull ?: continue
            val text = (o["extract"] as? JsonPrimitive)?.contentOrNull ?: continue
            if ((o["missing"] != null)) continue
            out[title] = text
        }
        // العناوين قد تُعاد توجيهها؛ نطابق ما طُلب بأول نتيجة إن اختلف الاسم.
        if (out.size == 1 && titles.size == 1 && titles.first() !in out) {
            out[titles.first()] = out.values.first()
        }
        return out
    }

    override fun news(query: String, lang: String): List<WebDoc> {
        val q = query.trim().take(120)
        if (q.isBlank()) return emptyList()
        val country = Locale.getDefault().country.ifBlank { "SA" }.uppercase(Locale.ROOT)
        for (c in listOf(country, "SA").distinct()) {
            val xml = get("$newsBase/rss/search?q=${enc(q)}&hl=$lang&gl=$c&ceid=$c:$lang") ?: continue
            val lines = ITEM.findAll(xml).take(10).mapNotNull { m ->
                val item = m.groupValues[1]
                val title = TITLE.find(item)?.groupValues?.get(1)?.let { clean(it) }.orEmpty()
                val date = DATE.find(item)?.groupValues?.get(1)?.let { clean(it) }.orEmpty()
                if (title.isBlank()) null else "• $title" + if (date.isNotBlank()) " ($date)" else ""
            }.toList()
            if (lines.isNotEmpty()) {
                return listOf(WebDoc("أخبار: $q", lines.joinToString("\n"), "$newsBase/rss/search?q=${enc(q)}", "news", lang))
            }
        }
        return emptyList()
    }

    private fun clean(s: String): String = s
        .replace("<![CDATA[", "").replace("]]>", "")
        .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
        .replace("&lt;", "<").replace("&gt;", ">")
        .trim()

    private companion object {
        /** خيوط مشتركة لطلبات الإنترنت المتوازية (لا تمنع إغلاق التطبيق). */
        val PARALLEL: java.util.concurrent.ExecutorService = java.util.concurrent.Executors.newCachedThreadPool { r ->
            Thread(r, "amine-web").apply { isDaemon = true }
        }
        const val MAX_BYTES = 1_500_000
        const val MAX_WIKI_CHARS = 8_000
        val ITEM = Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL)
        val TITLE = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
        val DATE = Regex("<pubDate>(.*?)</pubDate>", RegexOption.DOT_MATCHES_ALL)
    }
}

