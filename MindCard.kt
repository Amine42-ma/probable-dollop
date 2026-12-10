package com.amine.app.mind

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** بطاقة «عقل أمين» في الإعدادات: ما يعرفه، وما يتعلمه من الإنترنت، والنسخ الاحتياطي. */
@Composable
fun MindCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var stats by remember { mutableStateOf<MindStats?>(null) }
    var interests by remember { mutableStateOf<List<String>>(emptyList()) }
    var learnBackground by remember { mutableStateOf(MindPrefs.learnInBackground(context)) }
    var wifiOnly by remember { mutableStateOf(MindPrefs.wifiOnly(context)) }
    var keepHistory by remember { mutableStateOf(MindPrefs.keepHistory(context)) }
    var message by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var confirmWipe by remember { mutableStateOf(false) }

    fun refresh() {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                val engine = MindHub.get(context)
                engine.store.stats() to engine.store.topInterests(4, true).map { it.first.label }
            }
            stats = loaded.first
            interests = loaded.second
        }
    }

    LaunchedEffect(Unit) { refresh() }

    val pickBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                busy = true
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        val text = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }.orEmpty()
                        MindHub.get(context).store.importJson(text)
                    }.getOrNull()
                }
                message = if (result == null) {
                    "هذا الملف ليس نسخة احتياطية من ذاكرة أمين."
                } else {
                    "استوردت ${result.facts} من أقوالك و${result.episodes} من أحاديثك و${result.docs} نصاً."
                }
                busy = false
                refresh()
            }
        }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("عقل أمين: ذاكرة دائمة وتعلم من الإنترنت", style = MaterialTheme.typography.titleSmall)
            Text(
                "يحفظ على هاتفك ما تقوله له وما تنجزانه معاً، ولا ينساه إلا إن طلبت. يتعلم من الإنترنت (ويكيبيديا والأخبار، بلا مفتاح) " +
                    "عما تسأل عنه، فإذا انقطع الإنترنت أجابك مما حفظه، ونفّذ أوامر المنبه والمؤقت والإعدادات، ورتّب أفكارك، وجهّز برومبتاتك. " +
                    "ما يجيب عنه محلياً لا يغادر هاتفك."
            )
            val s = stats
            if (s != null) {
                Text(
                    "في ذاكرته الآن: ${s.facts} من أقوالك · ${s.episodes} من أحاديثكما · ${s.docs} معلومة من الإنترنت" +
                        if (s.tasks > 0) " · ${s.tasks} مهمة تنتظر الإنترنت" else "",
                    style = MaterialTheme.typography.bodySmall
                )
            }
            if (interests.isNotEmpty()) {
                Text(
                    "أكثر ما يلاحظ اهتمامك به: ${interests.joinToString("، ")}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("يتذكر أحاديثي ومهامي", Modifier.weight(1f))
                Switch(
                    checked = keepHistory,
                    onCheckedChange = {
                        keepHistory = it
                        MindPrefs.setKeepHistory(context, it)
                    }
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("يتعلم من الإنترنت في الخلفية", Modifier.weight(1f))
                Switch(
                    checked = learnBackground,
                    onCheckedChange = {
                        learnBackground = it
                        MindPrefs.setLearnInBackground(context, it)
                    }
                )
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("على Wi-Fi فقط (لا يستهلك بيانات الجوال)", Modifier.weight(1f))
                Switch(
                    checked = wifiOnly,
                    onCheckedChange = {
                        wifiOnly = it
                        MindPrefs.setWifiOnly(context, it)
                    }
                )
            }
            Text(
                "التعلم في الخلفية يرسل إلى ويكيبيديا وGoogle News عناوين المواضيع التي تسأل عنها فقط، لا كلامك ولا شاشتك.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        message = "أتعلم من الإنترنت…"
                        message = if (!MindHub.isOnline(context)) {
                            "لا يوجد إنترنت الآن. سيتعلم تلقائياً حين يعود."
                        } else {
                            val report = withContext(Dispatchers.IO) { runCatching { MindHub.get(context).evolve() }.getOrNull() }
                            when {
                                report == null -> "تعذر التعلم الآن."
                                report.topics == 0 -> "لا مواضيع جديدة تحتاج تعلماً الآن. كلما سألتني أكثر عرفت ما يهمك."
                                else -> "تعلمت عن ${report.topics} موضوعاً وأضفت ${report.docsAdded} معلومة جديدة."
                            }
                        }
                        busy = false
                        refresh()
                    }
                }
            ) { Text("🧠 تعلّم الآن من الإنترنت") }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    enabled = !busy,
                    onClick = {
                        scope.launch {
                            busy = true
                            val name = "amine-memory-" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) + ".json"
                            val ok = withContext(Dispatchers.IO) {
                                runCatching {
                                    val json = MindHub.get(context).store.exportJson(includeDocs = false)
                                    MindFiles.saveDownload(context, name, "application/json", json.toByteArray())
                                }.getOrDefault(false)
                            }
                            message = if (ok) {
                                "حفظت نسخة احتياطية باسم $name في التنزيلات/Amine (أقوالك وأحاديثك ونصوصك؛ معارف الإنترنت يعيد تعلمها وحده)."
                            } else {
                                "تعذر حفظ النسخة الاحتياطية."
                            }
                            busy = false
                        }
                    }
                ) { Text("تصدير نسخة") }
                OutlinedButton(
                    modifier = Modifier.weight(1f),
                    enabled = !busy,
                    onClick = { pickBackup.launch(arrayOf("*/*")) }
                ) { Text("استيراد نسخة") }
            }
            OutlinedButton(
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
                onClick = { confirmWipe = true }
            ) { Text("مسح ذاكرة أمين كلها") }
            if (message.isNotBlank()) {
                Text(message, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    if (confirmWipe) {
        AlertDialog(
            onDismissRequest = { confirmWipe = false },
            title = { Text("مسح ذاكرة أمين الدائمة؟") },
            text = {
                Text(
                    "سيُحذف كل ما حفظه عنك وكل ما تعلمه من الإنترنت وكل أحاديثكما، ولا يمكن التراجع. " +
                        "إن أردت الاحتفاظ بنسخة فاضغط «تصدير نسخة» أولاً."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmWipe = false
                    scope.launch {
                        withContext(Dispatchers.IO) { MindHub.get(context).store.wipeAll() }
                        message = "مسحت ذاكرة أمين."
                        refresh()
                    }
                }) { Text("نعم، امسح كل شيء") }
            },
            dismissButton = { TextButton(onClick = { confirmWipe = false }) { Text("إلغاء") } }
        )
    }
}
