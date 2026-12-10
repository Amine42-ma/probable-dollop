package com.amine.app.ai

import com.amine.app.data.model.AiMode
import com.amine.app.data.model.ApiFormat
import com.amine.app.data.model.ApiSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * مزود ذكاء اصطناعي مجاني بلا مفتاح (واجهة متوافقة مع OpenAI).
 *
 * تنبيه صريح: هذه خدمات عامة يملكها غيرك، وقد تتغير أو تتوقف أو تحدّ الاستخدام في أي وقت.
 * لذلك نجرّبها بالتتابع، ونؤجّل مؤقتاً أي مزود فشل، ويمكنك دائماً إضافة مزودك الخاص من الإعدادات.
 */
data class FreeProvider(
    val name: String,
    /** رابط /chat/completions الكامل. */
    val endpoint: String,
    /** اسم النموذج إن كان ثابتاً؛ الفارغ يعني: اكتشفه من [modelsUrl]. */
    val model: String = "",
    val modelsUrl: String = "",
    /** كلمات تُفضَّل في اسم النموذج المكتشف، بالترتيب. */
    val prefer: List<String> = emptyList()
)

object FreeProviders {
    val LIST: List<FreeProvider> = listOf(
        // الواجهة القديمة (legacy) لـ Pollinations: بلا مفتاح وقت كتابة هذا الكود.
        FreeProvider(
            name = "Pollinations",
            // «?referrer=» يمنع HttpAiClient من إضافة /chat/completions إلى الرابط (الرابط الصحيح هنا /openai).
            endpoint = "https://text.pollinations.ai/openai?referrer=amine-app",
            model = "openai"
        ),
        // OVHcloud AI Endpoints: وصول مجهول بحد طلبات منخفض لكل عنوان IP. النموذج يُكتشف تلقائياً.
        FreeProvider(
            name = "OVHcloud",
            endpoint = "https://oai.endpoints.kepler.ai.cloud.ovh.net/v1/chat/completions",
            modelsUrl = "https://oai.endpoints.kepler.ai.cloud.ovh.net/v1/models",
            prefer = listOf("llama-3", "llama", "qwen", "mistral", "gpt-oss")
        )
    )
}

/**
 * العميل الذكي: يستعمل مفتاحك إن وُجد، وإن غاب أو فشل (رصيد منتهٍ، مفتاح خاطئ، رابط خاطئ، ضغط…)
 * ينتقل تلقائياً إلى الذكاء المجاني. بهذا يعمل أمين دون أي API.
 */
class SmartAiClient(private val http: HttpAiClient = HttpAiClient()) : AiClient {

    /** اسم المزود الذي أجاب آخر مرة (للتشخيص). */
    @Volatile
    var lastUsed: String = ""
        private set

    private val cooldownUntil = ConcurrentHashMap<String, Long>()
    private val discovered = ConcurrentHashMap<String, Pair<String, Long>>()

    private val quick: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    override fun warmUp(settings: ApiSettings) {
        if (settings.usesOwnKey) http.warmUp(settings)
        // v9.4: نفتح الاتصال (DNS + TLS) مع المزودين المجانيين أيضاً لحظة سماع صوتك، فيبدأ الرد أسرع.
        if (settings.useFree && (!settings.usesOwnKey || settings.mode != AiMode.KEY_ONLY)) {
            FreeProviders.LIST.forEach { http.warmUrl(it.endpoint) }
        }
    }

    override suspend fun complete(
        settings: ApiSettings,
        request: AiRequest,
        onDelta: (String) -> Unit
    ): AiResponse {
        var ownError: ApiException? = null
        if (settings.usesOwnKey) {
            var emitted = 0
            try {
                val r = http.complete(settings, request) { emitted += it.length; onDelta(it) }
                lastUsed = "مفتاحك"
                return r
            } catch (e: ApiException) {
                // لا بديل إن عطّل المستخدم المجاني، أو بدأ الرد بالوصول (لا نكرره)، أو لا إنترنت أصلاً.
                if (settings.mode == AiMode.KEY_ONLY || emitted > 0 || e.kind == ErrorKind.NETWORK) throw e
                if (e.kind == ErrorKind.TRUNCATED || e.kind == ErrorKind.NEEDS_USER) throw e
                ownError = e
            }
        }
        if (!settings.useFree) {
            throw ApiException(ErrorKind.NOT_CONFIGURED, "وضعك «مفتاحي فقط» ولا مفتاح عندك. أضف مفتاحاً أو غيّر الوضع من الإعدادات.")
        }
        if (request.sensitive && !settings.freeSeesScreen) {
            // لا نرسل نص الشاشة أو ملفاتك إلى خدمة مجانية مجهولة دون إذنك.
            throw ownError ?: ApiException(
                ErrorKind.NEEDS_USER,
                "هذه المهمة تحتاج رؤية الشاشة، والذكاء المجاني ممنوع من رؤيتها. فعّل «السماح للمجاني برؤية الشاشة» من الإعدادات."
            )
        }
        return runFree(request, onDelta, ownError)
    }

    /**
     * v9.4 — سباق: نسأل كل المزودين المجانيين في نفس اللحظة، وأول من يبدأ بالرد يفوز ويُلغى الباقون فوراً.
     * قبلها كنا ننتظر الأول حتى يفشل (قد يستغرق دقائق) ثم نجرب الثاني. الآن سرعة الرد = سرعة أسرع مزود متاح.
     */
    private suspend fun runFree(
        request: AiRequest,
        onDelta: (String) -> Unit,
        ownError: ApiException?
    ): AiResponse = coroutineScope {
        val now = System.currentTimeMillis()
        val ready = FreeProviders.LIST.filter { (cooldownUntil[it.name] ?: 0L) <= now }
        // إن كانوا كلهم مؤجَّلين نجربهم كلهم على أي حال (التأجيل تحسين، لا منع).
        val pool = ready.ifEmpty { FreeProviders.LIST }
        val req = request.copy(
            maxTokens = minOf(request.maxTokens, FREE_TOTAL_TOKENS),
            chunk = FREE_CHUNK_TOKENS
        )
        val winner = AtomicReference<String?>(null)
        val result = CompletableDeferred<AiResponse>()
        val remaining = AtomicInteger(pool.size)
        val lastError = AtomicReference<ApiException?>(null)
        val jobs = ConcurrentHashMap<String, Job>()

        fun claim(name: String): Boolean {
            if (winner.compareAndSet(null, name)) {
                // فاز هذا المزود: نلغي البقية فوراً لنوفر الشبكة.
                jobs.forEach { (other, job) -> if (other != name) job.cancel() }
                return true
            }
            return winner.get() == name
        }

        fun failed(e: ApiException) {
            lastError.set(e)
            if (remaining.decrementAndGet() <= 0 && !result.isCompleted) {
                result.completeExceptionally(e)
            }
        }

        for (p in pool) {
            jobs[p.name] = launch(start = CoroutineStart.LAZY) {
                try {
                    val model = p.model.ifBlank { discoverModel(p) }
                    if (model == null) {
                        cooldownUntil[p.name] = System.currentTimeMillis() + COOLDOWN_BAD_MODEL_MS
                        failed(ApiException(ErrorKind.BAD_REQUEST, "لم أجد نموذجاً عند ${p.name}."))
                        return@launch
                    }
                    val cfg = ApiSettings(
                        apiKey = "", // بلا مفتاح: HttpAiClient لا يرسل ترويسة Authorization حينها
                        model = model,
                        endpoint = p.endpoint,
                        format = ApiFormat.OPENAI,
                        maxTokens = FREE_TOTAL_TOKENS,
                        mode = AiMode.KEY_ONLY
                    )
                    val r = http.complete(cfg, req) { delta ->
                        if (claim(p.name)) onDelta(delta)
                        else throw CancellationException("خسر السباق")
                    }
                    if (claim(p.name)) {
                        lastUsed = p.name
                        cooldownUntil.remove(p.name)
                        result.complete(r)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ApiException) {
                    cooldownUntil[p.name] = System.currentTimeMillis() + cooldownFor(e.kind)
                    if (winner.get() == p.name) result.completeExceptionally(e) // انقطع الفائز بعد أن بدأ
                    else failed(e)
                } catch (e: Exception) {
                    val ex = ApiException(ErrorKind.UNKNOWN, e.message ?: "خطأ في ${p.name}")
                    if (winner.get() == p.name) result.completeExceptionally(ex) else failed(ex)
                }
            }
        }
        jobs.values.forEach { it.start() }
        // حارس: إن لم يبدأ أي مزود بالرد خلال مهلة معقولة لا نترك المستخدم ينتظر دقائق.
        val watchdog = launch {
            delay(FIRST_TOKEN_MS)
            if (winner.get() == null && !result.isCompleted) {
                result.completeExceptionally(
                    lastError.get() ?: ApiException(ErrorKind.SERVER, "الذكاء المجاني بطيء جداً الآن. جرّب بعد قليل.")
                )
            }
        }
        try {
            result.await()
        } catch (e: ApiException) {
            throw if (e.kind == ErrorKind.SERVER && ownError != null && winner.get() == null) ownError else e
        } finally {
            watchdog.cancel()
            jobs.values.forEach { it.cancel() }
        }
    }

    private fun cooldownFor(kind: ErrorKind): Long = when (kind) {
        ErrorKind.RATE_LIMIT -> 60_000L
        ErrorKind.AUTH, ErrorKind.BAD_REQUEST, ErrorKind.QUOTA -> 30 * 60_000L
        else -> 3 * 60_000L
    }

    /** يطلب قائمة نماذج المزود (عامة) ويختار نموذج محادثة مناسباً، ويحفظ الاختيار ست ساعات. */
    private suspend fun discoverModel(p: FreeProvider): String? {
        if (p.modelsUrl.isBlank()) return null
        val cached = discovered[p.name]
        if (cached != null && cached.second > System.currentTimeMillis()) return cached.first
        val ids = withContext(Dispatchers.IO) {
            runCatching {
                quick.newCall(Request.Builder().url(p.modelsUrl).get().build()).execute().use { r ->
                    if (!r.isSuccessful) return@use emptyList<String>()
                    val root = json.parseToJsonElement(r.body?.string().orEmpty()) as? JsonObject
                    val data = root?.get("data") as? JsonArray ?: return@use emptyList<String>()
                    data.mapNotNull { (it as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull }
                }
            }.getOrDefault(emptyList())
        }
        val chat = ids.filterNot { id ->
            NOT_CHAT.any { id.contains(it, ignoreCase = true) }
        }
        val pick = p.prefer.firstNotNullOfOrNull { key ->
            chat.firstOrNull { it.contains(key, ignoreCase = true) }
        } ?: chat.firstOrNull()
        if (pick != null) discovered[p.name] = pick to (System.currentTimeMillis() + 6 * 3_600_000L)
        return pick
    }

    private companion object {
        const val FREE_TOTAL_TOKENS = 12_000
        const val FREE_CHUNK_TOKENS = 3_500
        const val COOLDOWN_BAD_MODEL_MS = 10 * 60_000L
        /** أقصى انتظار لأول حرف من أي مزود مجاني. */
        const val FIRST_TOKEN_MS = 25_000L
        val NOT_CHAT = listOf("embed", "whisper", "tts", "speech", "image", "vision-only", "rerank", "moderation", "stable-diffusion", "flux")
    }
}
