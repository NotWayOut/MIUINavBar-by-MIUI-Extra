package io.github.NotWayOut.MIUINavBar.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import io.github.NotWayOut.MIUINavBar.App
import io.github.NotWayOut.MIUINavBar.BuildConfig
import io.github.NotWayOut.MIUINavBar.R
import io.github.NotWayOut.MIUINavBar.config.PREFS_GROUP
import io.github.NotWayOut.MIUINavBar.config.commitConfigChange
import io.github.NotWayOut.MIUINavBar.config.getBooleanOr
import io.github.NotWayOut.MIUINavBar.config.getIntOr
import io.github.NotWayOut.MIUINavBar.config.sendConfigChangedBroadcast
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CardDefaults
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Slider
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.TopAppBar
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.extended.Back
import top.yukonga.miuix.kmp.icon.extended.Close
import top.yukonga.miuix.kmp.icon.extended.Info
import top.yukonga.miuix.kmp.icon.extended.Lock
import top.yukonga.miuix.kmp.overlay.OverlayDialog
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import kotlin.math.roundToInt
import java.util.concurrent.TimeUnit

/**
 * 界面使用的配置存储。
 *
 * 框架已绑定时使用 XposedService 远程首选项（Hook 侧可见），可读写；
 * 未绑定时仅以私有文件作为只读展示兜底，[ConfigStorage.writable] 为 false，
 * 界面不会静默写入私有配置导致与 Hook 侧脱节。
 */
data class ConfigStorage(
    val prefs: SharedPreferences,
    val writable: Boolean,
)

@Composable
fun rememberSharedPreferences(): ConfigStorage {
    val context = LocalContext.current
    val service = App.serviceState.value
    val storage = remember(context, service) {
        val remote = service?.let { runCatching { it.getRemotePreferences(PREFS_GROUP) }.getOrNull() }
        if (remote != null) {
            ConfigStorage(remote, writable = true)
        } else {
            ConfigStorage(
                context.getSharedPreferences(PREFS_GROUP, Context.MODE_PRIVATE),
                writable = false,
            )
        }
    }
    // 同一 SharedPreferences 实例只注册一次监听，避免每个行组件重复注册导致
    // 一次写入触发 N 次回调 / N 次 version 自增
    DisposableEffect(storage.prefs) {
        PrefsState.observe(storage.prefs)
        onDispose { }
    }
    return storage
}

/** 配置状态：版本号在配置变化时自增，供依赖配置的界面刷新 */
object PrefsState {
    val version = mutableIntStateOf(0)

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    private val singleListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        notifyChanged()
    }
    private val observed = java.util.IdentityHashMap<SharedPreferences, Boolean>()

    /** 对同一 prefs 实例只注册一次监听（全局单一监听器，强引用持有） */
    fun observe(prefs: SharedPreferences) {
        synchronized(observed) {
            if (observed.containsKey(prefs)) return
            // 注册成功后才记录，注册失败允许下次重试
            val ok = runCatching { prefs.registerOnSharedPreferenceChangeListener(singleListener) }.isSuccess
            if (ok) observed[prefs] = true
        }
    }

    /** 配置发生变化（如恢复备份）后调用，通知界面刷新（可跨线程调用） */
    fun notifyChanged() {
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            version.intValue += 1
        } else {
            mainHandler.post { version.intValue += 1 }
        }
    }
}

/** 通知 SystemUI 配置已变更，触发小白条配置热刷新（仅在写入配置时调用） */
fun notifySystemUiConfigChanged(context: Context) {
    sendConfigChangedBroadcast(context)
}

/** 记录当前打开的弹窗，使返回键优先关闭弹窗而非返回上一页（按界面实例隔离） */
class DialogDismissRegistry {
    private val lock = Any()
    private val dismissers = mutableListOf<() -> Unit>()
    var openCount by mutableIntStateOf(0)
        private set

    val hasOpenDialog: Boolean get() = openCount > 0

    fun register(dismiss: () -> Unit): () -> Unit {
        val size = synchronized(lock) {
            dismissers.add(dismiss)
            dismissers.size
        }
        openCount = size
        return {
            val remaining = synchronized(lock) {
                dismissers.remove(dismiss)
                dismissers.size
            }
            openCount = remaining
        }
    }

    fun dismissTop() {
        val callback = synchronized(lock) { dismissers.lastOrNull() }
        callback?.invoke()
    }
}

/** 当前界面实例的弹窗返回键注册表 */
val LocalDialogDismissRegistry = staticCompositionLocalOf<DialogDismissRegistry?> { null }

/** 弹窗打开期间注册返回键关闭回调 */
@Composable
fun RegisterDialogDismiss(show: Boolean, onDismiss: () -> Unit) {
    if (show) {
        val registry = LocalDialogDismissRegistry.current
        DisposableEffect(show, registry) {
            val unregister = registry?.register(onDismiss) ?: {}
            onDispose { unregister() }
        }
    }
}

/** 绑定布尔配置的开关行，变更即时写入 SharedPreferences */
@Composable
fun SwitchRow(
    key: String,
    title: String,
    summary: String? = null,
    enabled: Boolean = true,
    defaultValue: Boolean = false,
    onCheckedChange: ((Boolean) -> Unit)? = null,
) {
    val storage = rememberSharedPreferences()
    val prefs = storage.prefs
    val context = LocalContext.current
    val version = PrefsState.version.value
    var checked by remember(prefs, key, version) {
        mutableStateOf(prefs.getBooleanOr(key, defaultValue))
    }
    var writeSeq by remember(prefs, key) { mutableIntStateOf(0) }
    SwitchPreference(
        title = title,
        summary = summary,
        checked = checked,
        onCheckedChange = { newValue ->
            if (!storage.writable) {
                android.widget.Toast.makeText(
                    context,
                    R.string.config_unavailable,
                    android.widget.Toast.LENGTH_LONG
                ).show()
            } else {
                val seq = ++writeSeq
                checked = newValue
                commitConfigChange(context, prefs, onResult = { ok ->
                    if (seq == writeSeq) {
                        if (ok) {
                            checked = newValue
                            PrefsState.notifyChanged()
                            onCheckedChange?.invoke(newValue)
                        } else {
                            checked = prefs.getBooleanOr(key, defaultValue)
                            android.widget.Toast.makeText(
                                context,
                                R.string.config_save_failed,
                                android.widget.Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }) { editor ->
                    editor.putBoolean(key, newValue)
                }
            }
        },
        enabled = enabled,
    )
}

/** 精确输入弹窗请求，由页面级 overlay 持有，避免随 LazyColumn item 回收被销毁 */
data class SliderInputRequest(
    val key: String,
    val title: String,
    val initialValue: String,
    val min: Int,
    val max: Int,
) : java.io.Serializable

/** 绑定整型配置的滑块行，标题下方显示当前值与单位，点按可精确输入 */
@Composable
fun SliderRow(
    key: String,
    title: String,
    defaultValue: Int,
    min: Int,
    max: Int,
    unit: String,
    onRequestInput: (SliderInputRequest) -> Unit,
) {
    val storage = rememberSharedPreferences()
    val prefs = storage.prefs
    val context = LocalContext.current
    val version = PrefsState.version.value
    var committed by remember(prefs, key, version) {
        mutableIntStateOf(prefs.getIntOr(key, defaultValue).coerceIn(min, max))
    }
    var value by remember(prefs, key, version) {
        mutableIntStateOf(prefs.getIntOr(key, defaultValue).coerceIn(min, max))
    }
    var writeSeq by remember(prefs, key) { mutableIntStateOf(0) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = true) {
                if (!storage.writable) {
                    android.widget.Toast.makeText(
                        context,
                        R.string.config_unavailable,
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                } else {
                    onRequestInput(
                        SliderInputRequest(
                            key = key,
                            title = title,
                            initialValue = value.toString(),
                            min = min,
                            max = max,
                        )
                    )
                }
            }
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = title,
                style = MiuixTheme.textStyles.body1,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = "$value $unit",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { value = it.roundToInt().coerceIn(min, max) },
            onValueChangeFinished = {
                val newValue = value.coerceIn(min, max)
                if (newValue == committed) return@Slider
                if (!storage.writable) {
                    value = committed
                    android.widget.Toast.makeText(
                        context,
                        R.string.config_unavailable,
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                } else {
                    val seq = ++writeSeq
                    commitConfigChange(context, prefs, onResult = { ok ->
                        if (seq == writeSeq) {
                            if (ok) {
                                committed = newValue
                                PrefsState.notifyChanged()
                            } else {
                                if (value == newValue) value = committed
                                android.widget.Toast.makeText(
                                    context,
                                    R.string.config_save_failed,
                                    android.widget.Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }) { editor ->
                        editor.putInt(key, newValue)
                    }
                }
            },
            modifier = Modifier.padding(top = 4.dp),
            valueRange = min.toFloat()..max.toFloat(),
        )
    }
}

/** 箭头跳转行 */
@Composable
fun ArrowRow(
    title: String,
    summary: String? = null,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    ArrowPreference(
        title = title,
        summary = summary,
        onClick = onClick,
        enabled = enabled,
    )
}

/** 文本输入对话框（由 show 驱动显隐，调用方保持组合不提前移除） */
@Composable
fun InputDialog(
    title: String,
    initialValue: String,
    show: Boolean = true,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
) {
    var text by remember(show, initialValue) { mutableStateOf(initialValue) }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    LaunchedEffect(show) {
        if (!show) {
            keyboard?.hide()
            return@LaunchedEffect
        }
        // 弹层窗口拿到焦点后再请求输入框焦点，避免首次拉起失败
        delay(120)
        runCatching { focusRequester.requestFocus() }
        runCatching { keyboard?.show() }
    }
    OverlayDialog(
        title = title,
        show = show,
        onDismissRequest = onDismiss,
    ) {
        RegisterDialogDismiss(show = show, onDismiss = onDismiss)
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .imePadding(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TextField(
                value = text,
                onValueChange = { text = it },
                label = title,
                modifier = Modifier.focusRequester(focusRequester),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Button(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(text = stringResource(R.string.cancel))
                }
                Button(
                    onClick = {
                        onConfirm(text)
                    },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) {
                    Text(text = stringResource(R.string.ok))
                }
            }
        }
    }
}

/** 确认对话框（由 show 驱动显隐，调用方保持组合不提前移除） */
@Composable
fun ConfirmDialog(
    title: String,
    summary: String,
    show: Boolean = true,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    OverlayDialog(
        title = title,
        summary = summary,
        show = show,
        onDismissRequest = onDismiss,
    ) {
        RegisterDialogDismiss(show = show, onDismiss = onDismiss)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Button(
                onClick = onDismiss,
                modifier = Modifier.weight(1f),
            ) {
                Text(text = stringResource(R.string.cancel))
            }
            Button(
                onClick = onConfirm,
                modifier = Modifier.weight(1f),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text(text = stringResource(R.string.confirm))
            }
        }
    }
}

/** libxposed API 101 为模块所需的最低框架 API 版本 */
private const val REQUIRED_API = 101

/** 框架名称未知时的回退值 */
private const val DEFAULT_FRAMEWORK_NAME = "LSPosed"

private enum class FrameworkStatus { Checking, Ok, Unsupported, Inactive, NoRoot }

private data class StatusColors(val background: Color, val accent: Color)

private val rootCheckMutex = Mutex()

/* * 主页顶部框架状态卡片：展示模块激活状态、框架 API 版本与 Root 权限  */
@Composable
fun FrameworkStatusCard() {
    val service = App.serviceState.value
    val frameworkName = remember(service) {
        runCatching { service?.frameworkName }.getOrNull() ?: DEFAULT_FRAMEWORK_NAME
    }
    val apiVersion = remember(service) { runCatching { service?.apiVersion }.getOrNull() }
    var rootGranted by remember(service) { mutableStateOf<Boolean?>(null) }
    var refreshTick by remember { mutableIntStateOf(0) }

    // 仅在模块已激活且框架版本满足要求时检测 Root，避免无谓的授权弹窗
    LaunchedEffect(service, apiVersion, refreshTick) {
        rootGranted = null
        if (service != null && apiVersion != null && apiVersion >= REQUIRED_API) {
            rootGranted = withContext(Dispatchers.IO) {
                rootCheckMutex.withLock { checkRoot() }
            }
        }
    }

    val status = when {
        service == null -> FrameworkStatus.Inactive
        apiVersion == null || apiVersion < REQUIRED_API -> FrameworkStatus.Unsupported
        rootGranted == null -> FrameworkStatus.Checking
        rootGranted == false -> FrameworkStatus.NoRoot
        else -> FrameworkStatus.Ok
    }
    val colors = statusColors(status)

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.defaultColors(
            color = colors.background,
            contentColor = MiuixTheme.colorScheme.onSurface,
        ),
        onClick = { refreshTick++ },
        showIndication = true,
        pressFeedbackType = PressFeedbackType.Tilt,
    ) {
        Box(modifier = Modifier.fillMaxWidth()) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .offset(50.dp, 38.dp),
                contentAlignment = Alignment.BottomEnd,
            ) {
                Icon(
                    imageVector = when (status) {
                        FrameworkStatus.Ok -> ImageVector.vectorResource(
                            R.drawable.ic_check_circle_outline
                        )

                        FrameworkStatus.NoRoot -> MiuixIcons.Lock
                        FrameworkStatus.Inactive -> ImageVector.vectorResource(
                            R.drawable.ic_error_outline
                        )

                        FrameworkStatus.Checking -> MiuixIcons.Info
                        else -> MiuixIcons.Close
                    },
                    contentDescription = null,
                    modifier = Modifier.size(170.dp),
                    tint = colors.accent,
                )
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            ) {
                Text(
                    text = stringResource(
                        when (status) {
                            FrameworkStatus.Ok -> R.string.framework_ok
                            FrameworkStatus.Checking -> R.string.framework_checking
                            FrameworkStatus.Unsupported -> R.string.framework_unsupported
                            FrameworkStatus.Inactive -> R.string.framework_inactive
                            FrameworkStatus.NoRoot -> R.string.framework_no_root
                        }
                    ),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.module_version, BuildConfig.VERSION_NAME),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                )
                Spacer(Modifier.height(36.dp))
                Text(
                    text = stringResource(
                        when (status) {
                            FrameworkStatus.Ok -> R.string.framework_ok_tips
                            FrameworkStatus.Checking -> R.string.framework_checking_tips
                            FrameworkStatus.Unsupported -> R.string.framework_unsupported_tips
                            FrameworkStatus.Inactive -> R.string.framework_inactive_tips
                            FrameworkStatus.NoRoot -> R.string.framework_no_root_tips
                        },
                        frameworkName,
                        REQUIRED_API,
                    ),
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = MiuixTheme.colorScheme.onSurface.copy(alpha = 0.8f),
                )
            }
        }
    }
}

/** 通过 su 检测 Root 权限（在 IO 线程执行，带超时与进程回收） */
private fun checkRoot(): Boolean = runCatching {
    val process = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
    try {
        val finished = process.waitFor(3, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            runCatching { process.waitFor(1, TimeUnit.SECONDS) }
            return@runCatching false
        }
        val output = runCatching {
            process.inputStream.bufferedReader().use { it.readText() }
        }.getOrDefault("")
        process.exitValue() == 0 && output.contains("uid=0")
    } finally {
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
        if (process.isAlive) process.destroyForcibly()
    }
}.getOrDefault(false)

@Composable
private fun statusColors(status: FrameworkStatus): StatusColors {
    val isDark = MiuixTheme.colorScheme.background.luminanceIsDark()
    return when (status) {
        FrameworkStatus.Ok -> StatusColors(
            background = if (isDark) Color(0xFF1A3825) else Color(0xFFDFFAE4),
            accent = Color(0xFF36D167),
        )

        FrameworkStatus.Checking -> StatusColors(
            background = if (isDark) Color(0xFF2B2B33) else Color(0xFFF0F0F4),
            accent = Color(0xFF8A8A8A),
        )

        FrameworkStatus.NoRoot -> StatusColors(
            background = if (isDark) Color(0xFF3A2F14) else Color(0xFFFFF6DE),
            accent = Color(0xFFFFB300),
        )

        else -> StatusColors(
            background = if (isDark) Color(0xFF381A1A) else Color(0xFFFAEEEE),
            accent = Color(0xFFF72727),
        )
    }
}

private fun Color.luminanceIsDark(): Boolean = (red * 0.299f + green * 0.587f + blue * 0.114f) < 0.5f

/**
 * 通用页面骨架：顶部标题栏 + 可滚动内容。
 *
 * [showModuleName] 为 true 时左上角显示放大的模块名（HyperEars / InstallerX 风格，
 * 大小参考 Fuck Home），否则显示带返回键的页面标题。
 *
 * [overlay] 用于放置 OverlayDialog 等弹窗组件——miuix 的弹窗依赖 Scaffold 的 popupHost，
 * 必须声明在 Scaffold 内部（即本槽位中）才能正常弹出。
 */
@Composable
fun SettingsScaffold(
    title: String,
    onBack: (() -> Unit)? = null,
    showModuleName: Boolean = false,
    overlay: @Composable () -> Unit = {},
    content: LazyListScope.() -> Unit,
) {
    // 大标题折叠行为：与滚动列表共享同一个 scrollBehavior 才会产生联动
    val scrollBehavior = if (showModuleName) MiuixScrollBehavior() else null
    Scaffold(
        topBar = {
            if (showModuleName) {
                // 大标题顶栏：滚动后折叠为小标题（miuix 原生行为）
                TopAppBar(
                    title = stringResource(R.string.app_name),
                    scrollBehavior = scrollBehavior,
                )
            } else {
                SmallTopAppBar(
                    title = title,
                    navigationIcon = {
                        if (onBack != null) {
                            IconButton(onClick = onBack) {
                                Icon(
                                    imageVector = MiuixIcons.Back,
                                    contentDescription = stringResource(R.string.nav_back),
                                )
                            }
                        }
                    },
                )
            }
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding()
                    .imePadding()
                    .then(
                        scrollBehavior?.let { Modifier.nestedScroll(it.nestedScrollConnection) }
                            ?: Modifier
                    ),
                contentPadding = PaddingValues(
                    start = 12.dp,
                    end = 12.dp,
                    top = padding.calculateTopPadding() + 8.dp,
                    bottom = 24.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) { content() }
            overlay()
        }
    }
}
