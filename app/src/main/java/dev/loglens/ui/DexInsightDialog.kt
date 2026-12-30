package dev.loglens.ui

import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.loglens.data.ApkProbe
import dev.loglens.data.DexProbe
import dev.loglens.ui.mx.AlertDialog
import dev.loglens.ui.mx.Text
import dev.loglens.ui.mx.TextButton
import dev.loglens.ui.theme.LocalLogPalette
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 「这段代码在做什么」：不用导入任何文件，直接从目标 App 装着的 APK 里把方法体读出来。
 *
 * 名字仍然是混淆的（对方没有公开对照表，这点改变不了），但**它调用了哪些框架方法、引用了哪些字符串**
 * 是真的——崩溃原因基本就藏在这两样里：`String.length` 上 NPE、`Resources.getColor` 抛 NotFound、
 * `JSONObject.get` 抛 JSONException，都能一眼对上异常类型。
 */
@Composable
fun DexInsightDialog(
    context: Context,
    packageName: String,
    trace: String,
    onDismiss: () -> Unit
) {
    val palette = LocalLogPalette.current
    var loading by remember { mutableStateOf(true) }
    var rows by remember { mutableStateOf<List<ApkProbe.Reading>>(emptyList()) }
    var error by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        loading = true
        val result = withContext(Dispatchers.IO) {
            runCatching { ApkProbe.read(context, packageName, trace) }
        }
        result.exceptionOrNull()?.let { error = it.message ?: it.javaClass.simpleName }
        rows = result.getOrDefault(emptyList()).filter { it.insight != null }
        loading = false
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("这段代码在做什么", style = MaterialTheme.typography.titleSmall) },
        text = {
            Column(
                Modifier
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                when {
                    loading -> Text(
                        "正在读 $packageName 的安装包…",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.info
                    )

                    error != null -> Text(
                        "读失败：$error",
                        style = MaterialTheme.typography.bodySmall,
                        color = palette.warn
                    )

                    rows.isEmpty() -> {
                        Text(
                            "读不出来。通常是这几种情况：没有可用的 shell 通道去取对方安装包、" +
                                "这个包把 dex 加密了（加固），或者崩溃帧已经不在安装包里（热修/插件化）。",
                            style = MaterialTheme.typography.bodySmall,
                            color = palette.warn
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "它不是符号化：类名方法名依然是混淆的，因为对方没公开 mapping.txt。" +
                                "这条路给的是「这段代码调用了什么」，够用来对异常类型。",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    else -> rows.forEach { r ->
                        val i = r.insight ?: return@forEach
                        Text(
                            "${r.frame.clazz}.${r.frame.method}",
                            style = MaterialTheme.typography.labelMedium.copy(fontFamily = FontFamily.Monospace),
                            color = palette.info
                        )
                        val fw = i.frameworkCalls()
                        if (fw.isNotEmpty()) {
                            Text(
                                "调用了 " + fw.take(6).joinToString("、") +
                                    if (fw.size > 6) " 等 ${fw.size} 处" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                        if (i.strings.isNotEmpty()) {
                            Text(
                                "字符串 " + i.strings.take(5).joinToString("、") { "“$it”" },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onDismiss) {
                    Text("关闭", style = MaterialTheme.typography.labelLarge)
                }
            }
        }
    )
}
