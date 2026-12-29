package dev.loglens.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.loglens.data.AppRepository
import dev.loglens.data.Prefs
import dev.loglens.diag.ResourceRepo
import dev.loglens.ui.mx.Card
import dev.loglens.ui.mx.CardDefaults
import dev.loglens.ui.mx.ExperimentalMaterial3Api
import dev.loglens.ui.mx.Icon
import dev.loglens.ui.mx.IconButton
import dev.loglens.ui.mx.Scaffold
import dev.loglens.ui.mx.Text
import dev.loglens.ui.mx.TopAppBar
import dev.loglens.ui.mx.TopAppBarDefaults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import dev.loglens.ui.theme.LocalLogPalette

/**
 * 资源分析：日志里看不到的那半张图——谁在拿唤醒锁、谁在被 alarm 反复唤醒、
 * 内存涨到多少、电池什么温度、有没有被 Doze 限住。
 *
 * 全部走 dumpsys（shell 身份即可），一次点击取一份快照；不驻留、不后台采样。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ResourceScreen(
    prefs: Prefs,
    selected: AppRepository.AppItem?,
    onBack: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val palette = LocalLogPalette.current
    val target = selected?.label ?: prefs.lastLabel
    val pkg = selected?.packageName ?: prefs.lastPackage

    var sections by remember { mutableStateOf<List<ResourceRepo.Section>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var uid by remember { mutableStateOf(0) }

    LaunchedEffect(pkg) {
        loading = true
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val u = dev.loglens.shizuku.ShellRunner.uidOf(pkg) ?: 0
                uid = u
                ResourceRepo.snapshot(pkg, u)
            }.getOrElse { emptyList() }
        }
        sections = result
        loading = false
    }

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("资源分析", style = MaterialTheme.typography.titleLarge, color = colors.onSurface)
                        Text(
                            text = if (pkg.isNotBlank()) "$target · uid=$uid" else "还没选目标应用",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Rounded.ArrowBack, contentDescription = "返回")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (pkg.isBlank()) {
                Text(
                    "先回首页选一个目标应用，这里才能取它自己的唤醒锁、内存与 alarm。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant
                )
                return@Column
            }

            if (loading) {
                Text("正在取快照…", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }

            sections.forEach { section ->
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            SectionHeader(section.title)
                            Text(
                                text = if (section.found > 0) "命中 ${section.found}" else "未命中",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (section.found > 0) palette.warn else colors.onSurfaceVariant,
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }
                        Text(
                            section.conclusion,
                            style = MaterialTheme.typography.bodySmall,
                            color = colors.onSurface
                        )
                        Text(
                            section.body,
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 16.sp,
                            color = colors.onSurfaceVariant
                        )
                    }
                }
            }

            if (!loading && sections.isEmpty()) {
                Text(
                    "一项都没取到：多半是 Shizuku 没在运行，或系统限制了 dumpsys。回首页确认通道状态。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onSurfaceVariant
                )
            }
        }
    }
}
