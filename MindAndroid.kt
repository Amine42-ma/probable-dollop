package com.amine.app.mind

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.amine.app.AmineApp
import com.amine.app.R
import com.amine.app.ai.WriteKind
import com.amine.app.ai.WriteLength
import com.amine.app.ai.Writer
import com.amine.app.ai.WritingRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import java.io.File
import java.util.concurrent.TimeUnit

/** إعدادات «عقل أمين» (على الجهاز فقط). */
object MindPrefs {
    private const val FILE = "amine_mind"
    private fun prefs(context: Context) = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** يتعلم من الإنترنت في الخلفية عما تسأل عنه. */
    fun learnInBackground(context: Context): Boolean = prefs(context).getBoolean("learn_bg", true)
    fun setLearnInBackground(context: Context, value: Boolean) = prefs(context).edit().putBoolean("learn_bg", value).apply()

    /** لا يتعلم في الخلفية على بيانات الجوال (إلا على Wi-Fi أو شبكة غير محدودة). */
    fun wifiOnly(context: Context): Boolean = prefs(context).getBoolean("wifi_only", true)
    fun setWifiOnly(context: Context, value: Boolean) = prefs(context).edit().putBoolean("wifi_only", value).apply()

    /** يسجل أحاديثك ومهامك في الذاكرة الدائمة. */
    fun keepHistory(context: Context): Boolean = prefs(context).getBoolean("keep_history", true)
    fun setKeepHistory(context: Context, value: Boolean) = prefs(context).edit().putBoolean("keep_history", value).apply()
}

/** نقطة الوصول الوحيدة إلى عقل أمين (نسخة واحدة لكل التطبيق) + فحص الاتصال + الجدولة. */
object MindHub {
    @Volatile private var engine: MindEngine? = null

    fun get(context: Context): MindEngine {
        engine?.let { return it }
        synchronized(this) {
            engine?.let { return it }
            val created = MindEngine(MindStore(File(context.applicationContext.filesDir, "mind")), HttpWebSource())
            engine = created
            return created
        }
    }

    /** هل هناك شبكة تحمل الإنترنت؟ (إن تعذر الفحص نعتبره متصلاً ونترك الفشل الفعلي يقرر.) */
    fun isOnline(context: Context): Boolean {
        return try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val network = cm.activeNetwork ?: return false
            cm.getNetworkCapabilities(network)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
        } catch (e: Exception) {
            true
        }
    }

    fun isMetered(context: Context): Boolean {
        return try {
            (context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered
        } catch (e: Exception) {
            false
        }
    }

    /** يجدول التعلم الدوري من الإنترنت (كل 6 ساعات تقريباً، حين يتوفر الاتصال والبطارية ليست منخفضة). */
    fun schedule(context: Context) {
        runCatching {
            val request = PeriodicWorkRequestBuilder<MindWorker>(6, TimeUnit.HOURS)
                .setConstraints(
                    Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .setRequiresBatteryNotLow(true)
                        .build()
                )
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniquePeriodicWork("amine_mind_evolve", ExistingPeriodicWorkPolicy.KEEP, request)
        }
    }

    /** ينفذ المهام المؤجلة (مثل نص طلبته دون إنترنت) فور عودة الاتصال. */
    fun runWhenOnline(context: Context) {
        runCatching {
            val request = OneTimeWorkRequestBuilder<MindWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork("amine_mind_queue", ExistingWorkPolicy.APPEND_OR_REPLACE, request)
        }
    }
}

/** حفظ الملفات في التنزيلات/Amine (نفس مكان نصوص أمين الأخرى). */
object MindFiles {
    fun saveDownload(context: Context, name: String, mime: String, bytes: ByteArray): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Amine")
                }
                val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
                context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return false
            } else {
                File(context.getExternalFilesDir(null), name).writeBytes(bytes)
            }
            true
        } catch (e: Exception) {
            false
        }
    }
}

/** طلبات الكتابة المؤجلة: تُحفظ كـ JSON وتُكتب حين يعود الإنترنت. */
object MindWrites {
    fun encode(req: WritingRequest): String = buildJsonObject {
        put("kind", req.kind.name.lowercase())
        put("brief", req.brief)
        put("tone", req.tone)
        put("length", req.length?.name?.lowercase().orEmpty())
        put("web", req.useWeb)
        put("name", req.fileName)
    }.toString()

    fun decode(payload: String): WritingRequest? {
        val o = runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return null
        fun str(k: String) = (o[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
        val brief = str("brief")
        if (brief.isBlank()) return null
        val kind = WriteKind.parse(str("kind"))
        return WritingRequest(
            kind = kind,
            brief = brief,
            tone = str("tone"),
            length = WriteLength.parse(str("length")),
            useWeb = str("web").toBooleanStrictOrNull() ?: kind.web,
            fileName = str("name")
        )
    }

    /** ينجز كل الطلبات المؤجلة. كل طلب يفشل 4 مرات يُسقَط حتى لا يتكرر للأبد. */
    suspend fun process(context: Context, engine: MindEngine) {
        val tasks = engine.store.pendingTasks("write")
        if (tasks.isEmpty()) return
        val container = (context.applicationContext as AmineApp).container
        val settings = container.settingsRepository.current()
        for (t in tasks) {
            val req = decode(t.payload)
            if (req == null) {
                engine.store.completeTask(t.id)
                continue
            }
            try {
                val web = if (req.useWeb) {
                    engine.gatherWeb(req.brief, req.kind == WriteKind.NEWS || req.kind == WriteKind.ARTICLE)
                } else ""
                val result = Writer.compose(container.aiClient, settings, req, web)
                val text = Writer.tidy(result.text)
                if (text.isBlank()) {
                    engine.store.failTask(t.id)
                    continue
                }
                val name = Writer.fileNameFor(req)
                MindFiles.saveDownload(context, name, "text/plain", text.toByteArray())
                engine.saveWork(req.kind.label + ": " + req.brief.take(50), text)
                engine.store.completeTask(t.id)
                notifyDone(context, name, req.kind.label)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                engine.store.failTask(t.id)
            }
        }
    }

    private fun notifyDone(context: Context, name: String, kind: String) {
        try {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("mind", "عقل أمين", NotificationManager.IMPORTANCE_DEFAULT))
            val notification = NotificationCompat.Builder(context, "mind")
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setContentTitle("أنهى أمين كتابة طلبك")
                .setContentText("كتبت لك $kind وحفظتها باسم $name في التنزيلات/Amine")
                .setAutoCancel(true)
                .build()
            manager.notify(("mind-$name").hashCode(), notification)
        } catch (e: Exception) {
            // الإشعار اختياري (قد لا يكون إذنه ممنوحاً).
        }
    }
}

/** العامل الدوري: ينجز المهام المؤجلة ثم يتعلم من الإنترنت عما تهتم به، ولا يفعل شيئاً دون اتصال. */
class MindWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val context = applicationContext
        val engine = MindHub.get(context)
        val allowed = MindPrefs.learnInBackground(context) &&
            !(MindPrefs.wifiOnly(context) && MindHub.isMetered(context))
        withContext(Dispatchers.IO) {
            runCatching { MindWrites.process(context, engine) }
            if (allowed) {
                runCatching { engine.evolve() }
            }
            Unit
        }
        return Result.success()
    }
}
