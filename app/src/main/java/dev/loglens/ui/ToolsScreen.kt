package dev.loglens.ui

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.runtime.Composable
import top.yukonga.miuix.kmp.theme.MiuixTheme
import dev.loglens.ui.theme.AppType
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.loglens.data.AppRepository
import dev.loglens.data.Prefs
import dev.loglens.ui.mx.Button
import dev.loglens.ui.mx.Card
import dev.loglens.ui.mx.CardDefaults
import dev.loglens.ui.mx.ExperimentalMaterial3Api
import dev.loglens.ui.mx.Icon
import dev.loglens.ui.mx.IconButton
import dev.loglens.ui.mx.OutlinedButton
import dev.loglens.ui.mx.Scaffold
import dev.loglens.ui.mx.Text
import dev.loglens.ui.mx.TopAppBar
import dev.loglens.ui.mx.TopAppBarDefaults
import dev.loglens.ui.theme.LocalLogPalette

/**
 * 工具箱二级页：首页只留一个入口，把两个「重活」放在这里。
 * 两个功能都要先落一个目标应用，没选的时候按钮保持可用但给一句人话提示。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ToolsScreen(
    prefs: Prefs,
    selected: AppRepository.AppItem?,
    onOpenDiag: () -> Unit,
    onOpenForensics: () -> Unit,
    onOpenNet: () -> Unit,
    onOpenResources: () -> Unit,
    onOpenMcp: () -> Unit,
    onOpenFeedback: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val palette = LocalLogPalette.current

    val target = selected?.label ?: prefs.lastLabel

    Scaffold(
        containerColor = colors.background,
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            "工具箱",
                            style = AppType.titleLarge,
                            color = colors.onSurface
                        )
                        Text(
                            text = if (target.isNotBlank()) "当前目标：$target" else "还没选目标应用",
                            style = AppType.labelSmall,
                            color = colors.onSurfaceSecondary,
                            maxLines = 1
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "返回",
                            tint = colors.onSurface
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background)
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Spacer(Modifier.height(4.dp))

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SectionHeader("深度诊断")
                    Text(
                        "抓的是「这个应用为什么慢/为什么崩」：应用档案、137 时间轴、binder 调用聚类、" +
                            "进程与线程快照，一次采样出一份结论。",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary,
                        lineHeight = 18.sp
                    )
                    Button(
                        onClick = {
                            if (prefs.lastPackage.isBlank()) {
                                Toast.makeText(context, "先回首页选一个目标应用", Toast.LENGTH_SHORT).show()
                            } else {
                                onOpenDiag()
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("打开深度诊断")
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SectionHeader("取证包")
                    Text(
                        "把一个服务自己写的日志文件 + 指定 tag 的 logcat 尾部，收成一份带结论的证据包。" +
                            "默认适配屏幕采集服务，路径和 tag 都能改；不确定文件在哪，进去列一下目录就能选。",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary,
                        lineHeight = 18.sp
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = prefs.forensicLogPath.ifBlank { "未设置落盘路径" },
                            style = AppType.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = colors.onSurfaceSecondary,
                            maxLines = 1,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "进去改",
                            style = AppType.labelSmall,
                            color = palette.info
                        )
                    }
                    OutlinedButton(
                        onClick = onOpenForensics,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("打开取证包")
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SectionHeader("网络快照")
                    Text(
                        "把内核的连接表按应用摊开：谁在连谁的哪个端口、通没通、状态是什么。" +
                            "默认只看首页选中的目标应用，可切「全局」看整机。",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary,
                        lineHeight = 18.sp
                    )
                    OutlinedButton(
                        onClick = onOpenNet,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("打开网络快照")
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SectionHeader("资源分析")
                    Text(
                        "日志只能证明「报了错」，证明不了「谁在耗电」。这里把目标的唤醒锁、alarm、" +
                            "内存分段、电池温度和 Doze 状态一次抓出来——全走 dumpsys，不需要 root。",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary,
                        lineHeight = 18.sp
                    )
                    OutlinedButton(
                        onClick = onOpenResources,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("打开资源分析")
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SectionHeader("AI 接入")
                    Text(
                        "在手机上开一个本机 MCP 端点，让你电脑上的 AI 客户端（Claude Code / Cursor / Codex）" +
                            "直接读这份日志：先要状态、再看崩溃清单、按需取前因、按语法搜。只读、要 token、" +
                            "默认脱敏，没有清缓冲和改设置的口子。",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary,
                        lineHeight = 18.sp
                    )
                    OutlinedButton(
                        onClick = onOpenMcp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("打开 AI 接入")
                    }
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SectionHeader("问题反馈")
                    Text(
                        "LogLens 自己出问题时（采集拉不起来、悬浮窗不出现、直接崩了），这里摊开它自己的运行日志：" +
                            "启动、授权、启停、Shizuku 断连、落盘失败、崩溃现场。一键复制或分享，贴到 issue 就行。",
                        style = AppType.bodySmall,
                        color = colors.onSurfaceSecondary,
                        lineHeight = 18.sp
                    )
                    OutlinedButton(
                        onClick = onOpenFeedback,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp),
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        Text("打开问题反馈")
                    }
                }
            }

            Text(
                text = "诊断 / 取证 / 资源分析都会自动带上首页选中的目标应用；换应用回首页重选即可。AI 接入不受目标应用限制，读的是当前内存里的全部日志。",
                style = AppType.labelSmall,
                color = colors.onSurfaceSecondary,
                modifier = Modifier.padding(top = 4.dp, bottom = 16.dp)
            )
        }
    }
}
