package com.amine.app.mind

import kotlin.math.ln

/**
 * فهرس بحث BM25 صغير يعمل على الهاتف. يرجع مع كل نتيجة «التغطية»: نسبة كلمات السؤال
 * (موزونة بندرتها) الموجودة فعلاً في النص، لنعرف هل الجواب موجود حقاً أم مجرد تشابه ضعيف.
 */
class Bm25Index(private val ids: List<String>, texts: List<String>) {

    data class Hit(val id: String, val score: Double, val coverage: Double)

    private val postings = HashMap<String, ArrayList<IntArray>>()
    private val lengths = IntArray(texts.size)
    private val avgLen: Double
    private val n = texts.size

    init {
        var total = 0L
        texts.forEachIndexed { doc, text ->
            val tokens = MindText.tokens(text)
            lengths[doc] = tokens.size
            total += tokens.size
            val counts = HashMap<String, Int>()
            for (t in tokens) counts[t] = (counts[t] ?: 0) + 1
            for ((term, tf) in counts) postings.getOrPut(term) { ArrayList() }.add(intArrayOf(doc, tf))
        }
        avgLen = if (n == 0) 1.0 else maxOf(1.0, total.toDouble() / n)
    }

    private fun idf(df: Int): Double = ln(1.0 + (n - df + 0.5) / (df + 0.5))

    fun search(query: String, k: Int): List<Hit> {
        if (n == 0) return emptyList()
        val terms = MindText.tokens(query).distinct()
        if (terms.isEmpty()) return emptyList()
        val scores = HashMap<Int, Double>()
        val matched = HashMap<Int, Double>()
        var totalIdf = 0.0
        for (term in terms) {
            val list = postings[term]
            val w = idf(list?.size ?: 0)
            totalIdf += w
            if (list == null) continue
            for (p in list) {
                val doc = p[0]
                val tf = p[1].toDouble()
                val norm = tf * (K1 + 1) / (tf + K1 * (1 - B + B * lengths[doc] / avgLen))
                scores[doc] = (scores[doc] ?: 0.0) + w * norm
                matched[doc] = (matched[doc] ?: 0.0) + w
            }
        }
        if (totalIdf <= 0.0) return emptyList()
        return scores.entries
            .sortedByDescending { it.value }
            .take(k)
            .map { Hit(ids[it.key], it.value, (matched[it.key] ?: 0.0) / totalIdf) }
    }

    private companion object {
        const val K1 = 1.4
        const val B = 0.75
    }
}
