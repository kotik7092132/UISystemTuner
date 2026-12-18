package com.kotik.UISystemTuner

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.Keep
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Locale
import kotlin.math.roundToInt
import kotlin.system.exitProcess

// ============================================================================
// 1. ТОЧКА ВХОДА (MainActivity)
// ============================================================================

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val tunerViewModel: TunerViewModel = viewModel()
            UISystemTunerTheme {
                MainScreen(viewModel = tunerViewModel)
            }
        }
    }
}

@Composable
fun UISystemTunerTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = if (darkTheme) {
        dynamicDarkColorScheme(context)
    } else {
        dynamicLightColorScheme(context)
    }
    MaterialTheme(colorScheme = colorScheme, content = content)
}

// ============================================================================
// 2. СЕРВИС SHIZUKU (работает с правами Shell/Root без AIDL)
// ============================================================================

@Keep
class ShellUserService : Binder() {

    companion object {
        const val DESCRIPTOR = "com.kotik.UISystemTuner.ShellBinder"
        const val TX_EXEC = IBinder.FIRST_CALL_TRANSACTION
        const val TX_GET_UID = IBinder.FIRST_CALL_TRANSACTION + 1
        const val TX_DESTROY_SHIZUKU = IBinder.FIRST_CALL_TRANSACTION + 16777114
        const val TX_DESTROY_RAW = 16777114
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        when (code) {
            INTERFACE_TRANSACTION -> {
                reply?.writeString(DESCRIPTOR)
                return true
            }
            TX_EXEC -> {
                data.enforceInterface(DESCRIPTOR)
                val command = data.readString().orEmpty()
                val (exitCode, output) = runShell(command)
                reply?.writeNoException()
                reply?.writeInt(exitCode)
                reply?.writeString(output)
                return true
            }
            TX_GET_UID -> {
                data.enforceInterface(DESCRIPTOR)
                reply?.writeNoException()
                reply?.writeInt(Process.myUid())
                return true
            }
            TX_DESTROY_SHIZUKU, TX_DESTROY_RAW -> {
                exitProcess(0)
            }
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun runShell(command: String): Pair<Int, String> {
        return try {
            val process = ProcessBuilder("sh", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = BufferedReader(InputStreamReader(process.inputStream)).use {
                it.readText()
            }
            val exitCode = process.waitFor()
            exitCode to output
        } catch (e: Exception) {
            -1 to (e.message ?: "Unknown error")
        }
    }
}

// ============================================================================
// 3. МЕНЕДЖЕР SHIZUKU
// ============================================================================

sealed interface ShizukuState {
    data object NotInstalled : ShizukuState
    data object NotRunning : ShizukuState
    data object PermissionRequired : ShizukuState
    data object Connecting : ShizukuState
    data class Connected(val uid: Int) : ShizukuState
}

data class CommandResult(
    val exitCode: Int,
    val output: String
) {
    val isSuccess: Boolean get() = exitCode == 0
}

class ShizukuManager(private val context: Context) {

    companion object {
        private const val REQUEST_CODE = 1001
        const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    }

    private val _state = MutableStateFlow<ShizukuState>(ShizukuState.NotRunning)
    val state: StateFlow<ShizukuState> = _state.asStateFlow()

    private var shellBinder: IBinder? = null
    private var isBound = false

    private val userServiceArgs by lazy {
        Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShellUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("tuner_service")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)
            .tag("ui_system_tuner_shell")
    }

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            shellBinder = service
            isBound = true
            _state.value = ShizukuState.Connected(queryUid(service))
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            shellBinder = null
            isBound = false
            refreshState()
        }
    }

    private val binderReceivedListener = Shizuku.OnBinderReceivedListener { refreshState() }
    private val binderDeadListener = Shizuku.OnBinderDeadListener {
        shellBinder = null
        isBound = false
        refreshState()
    }
    private val permissionResultListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == REQUEST_CODE) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) {
                    bindService()
                } else {
                    _state.value = ShizukuState.PermissionRequired
                }
            }
        }

    fun init() {
        Shizuku.addBinderReceivedListenerSticky(binderReceivedListener)
        Shizuku.addBinderDeadListener(binderDeadListener)
        Shizuku.addRequestPermissionResultListener(permissionResultListener)
        refreshState()
    }

    fun release() {
        Shizuku.removeBinderReceivedListener(binderReceivedListener)
        Shizuku.removeBinderDeadListener(binderDeadListener)
        Shizuku.removeRequestPermissionResultListener(permissionResultListener)
        if (isBound) {
            try {
                Shizuku.unbindUserService(userServiceArgs, serviceConnection, true)
            } catch (_: Exception) { }
            isBound = false
        }
    }

    fun isShizukuInstalled(): Boolean {
        return try {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    fun refreshState() {
        if (!isShizukuInstalled()) {
            _state.value = ShizukuState.NotInstalled
            return
        }
        if (!Shizuku.pingBinder()) {
            _state.value = ShizukuState.NotRunning
            return
        }
        val granted = try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
        if (!granted) {
            _state.value = ShizukuState.PermissionRequired
            return
        }
        if (shellBinder != null && shellBinder!!.isBinderAlive) return
        bindService()
    }

    fun requestPermission() {
        if (!Shizuku.pingBinder()) {
            refreshState()
            return
        }
        try {
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                bindService()
            } else {
                Shizuku.requestPermission(REQUEST_CODE)
            }
        } catch (_: Exception) {
            refreshState()
        }
    }

    private fun bindService() {
        _state.value = ShizukuState.Connecting
        try {
            Shizuku.bindUserService(userServiceArgs, serviceConnection)
        } catch (_: Exception) {
            _state.value = ShizukuState.NotRunning
        }
    }

    private fun queryUid(binder: IBinder?): Int {
        if (binder == null) return -1
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(ShellUserService.DESCRIPTOR)
            binder.transact(ShellUserService.TX_GET_UID, data, reply, 0)
            reply.readException()
            reply.readInt()
        } catch (_: Exception) {
            -1
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    suspend fun exec(command: String): CommandResult = withContext(Dispatchers.IO) {
        val binder = shellBinder
        if (binder == null || !binder.isBinderAlive) {
            return@withContext CommandResult(-1, "Shizuku сервис не подключен")
        }
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ShellUserService.DESCRIPTOR)
            data.writeString(command)
            binder.transact(ShellUserService.TX_EXEC, data, reply, 0)
            reply.readException()
            val code = reply.readInt()
            val out = reply.readString().orEmpty().trimEnd()
            CommandResult(code, out)
        } catch (e: Exception) {
            CommandResult(-1, e.message ?: "Ошибка выполнения команды")
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    suspend fun getSetting(table: String, key: String): String? {
        val res = exec("settings get $table $key")
        if (!res.isSuccess) return null
        val value = res.output.trim()
        return if (value == "null" || value.isEmpty()) null else value
    }

    suspend fun putSetting(table: String, key: String, value: String): Boolean {
        return exec("settings put $table $key \"$value\"").isSuccess
    }

    suspend fun deleteSetting(table: String, key: String): Boolean {
        return exec("settings delete $table $key").isSuccess
    }
}

// ============================================================================
// 4. VIEWMODEL И ЛОГИКА ТВИКОВ
// ============================================================================

data class TunerUiState(
    val windowAnimScale: Float = 1.0f,
    val transitionAnimScale: Float = 1.0f,
    val animatorDurationScale: Float = 1.0f,
    val showTouches: Boolean = false,
    val pointerLocation: Boolean = false,
    val devOptionsEnabled: Boolean = false,
    val headsUpEnabled: Boolean = true,
    val demoModeAllowed: Boolean = false,
    val hiddenStatusIcons: Set<String> = emptySet(),
    val physicalDensity: String = "—",
    val overrideDensity: String = "",
    val minRefreshRate: String = "",
    val peakRefreshRate: String = "",
    val stayOnPlugged: Boolean = false,
    val lowPowerMode: Boolean = false,
    val shellOutput: String = "Готов к работе. Введите shell-команду ниже.",
    val isBusy: Boolean = false
)

data class HiddenActivityItem(
    val title: String,
    val subtitle: String,
    val commands: List<String>
)

class TunerViewModel(application: Application) : AndroidViewModel(application) {

    val shizuku = ShizukuManager(application)
    val shizukuState: StateFlow<ShizukuState> = shizuku.state

    private val _uiState = MutableStateFlow(TunerUiState())
    val uiState: StateFlow<TunerUiState> = _uiState.asStateFlow()

    private val _toastEvent = MutableSharedFlow<String>()
    val toastEvent: SharedFlow<String> = _toastEvent.asSharedFlow()

    val statusBarIconsCatalog = listOf(
        "rotate" to "Автоповорот",
        "alarm_clock" to "Будильник",
        "bluetooth" to "Bluetooth",
        "wifi" to "Wi-Fi",
        "volume" to "Без звука / Вибро",
        "zen" to "Не беспокоить",
        "hotspot" to "Точка доступа",
        "cast" to "Трансляция",
        "nfc" to "NFC",
        "headset" to "Наушники"
    )

    val hiddenActivities = listOf(
        HiddenActivityItem(
            title = "Factory Test (Автопоиск)",
            subtitle = "Запуск инженерной диагностики (CIT / MTK / Samsung / OPPO / AOSP)",
            commands = listOf(
                "am start -n com.miui.cit/.CitLauncherActivity",
                "am start -n com.mediatek.engineermode/.EngineerMode",
                "am start -n com.oplus.engineermode/.EngineerModeMain",
                "am start -n com.oppo.engineermode/.EngineerModeMain",
                "am start -n com.sec.android.app.factorytest/.FactoryTestMain",
                "am start -n com.iqoo.engineermode/.EngineerMode",
                "am start -n com.android.settings/.TestingSettings"
            )
        ),
        HiddenActivityItem(
            title = "System UI Tuner (AOSP)",
            subtitle = "Скрытая настройка статус-бара, часов с секундами и режима Demo",
            commands = listOf(
                "pm enable com.android.systemui/.tuner.TunerActivity; am start -n com.android.systemui/.tuner.TunerActivity"
            )
        ),
        HiddenActivityItem(
            title = "Инженерное меню сети (*#*#4636#*#*)",
            subtitle = "RadioInfo: принудительный 4G/5G, статистика SIM и пинг",
            commands = listOf(
                "am start -n com.android.phone/.settings.RadioInfo",
                "am start -n com.android.settings/.RadioInfo",
                "am start -n com.android.settings/.TestingSettings"
            )
        ),
        HiddenActivityItem(
            title = "Тестирование AOSP (TestingSettings)",
            subtitle = "Скрытый раздел информации о телефоне, батарее и Wi-Fi",
            commands = listOf(
                "am start -a android.intent.action.MAIN -n com.android.settings/.TestingSettings"
            )
        ),
        HiddenActivityItem(
            title = "Журнал уведомлений",
            subtitle = "Полная история всех входящих уведомлений",
            commands = listOf(
                "am start -n com.android.settings/.Settings\\\$NotificationStationActivity"
            )
        ),
        HiddenActivityItem(
            title = "Выбор диапазонов связи (BandMode)",
            subtitle = "Настройка радиочастотных диапазонов модема",
            commands = listOf(
                "am start -n com.android.settings/.BandMode"
            )
        ),
        HiddenActivityItem(
            title = "Для разработчиков",
            subtitle = "Быстрый переход в Developer Options",
            commands = listOf(
                "am start -a android.settings.APPLICATION_DEVELOPMENT_SETTINGS"
            )
        )
    )

    init {
        shizuku.init()
        viewModelScope.launch {
            shizukuState.collect { state ->
                if (state is ShizukuState.Connected) {
                    loadCurrentParameters()
                }
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        shizuku.release()
    }

    fun openShizukuApp() {
        val ctx = getApplication<Application>()
        val launchIntent = ctx.packageManager.getLaunchIntentForPackage(ShizukuManager.SHIZUKU_PACKAGE)
        if (launchIntent != null) {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(launchIntent)
        } else {
            viewModelScope.launch {
                _toastEvent.emit("Установите Shizuku из Google Play или GitHub")
            }
        }
    }

    fun loadCurrentParameters() {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }

            val winScale = shizuku.getSetting("global", "window_animation_scale")?.toFloatOrNull() ?: 1.0f
            val transScale = shizuku.getSetting("global", "transition_animation_scale")?.toFloatOrNull() ?: 1.0f
            val animScale = shizuku.getSetting("global", "animator_duration_scale")?.toFloatOrNull() ?: 1.0f

            val touches = shizuku.getSetting("system", "show_touches") == "1"
            val pointer = shizuku.getSetting("system", "pointer_location") == "1"
            val dev = shizuku.getSetting("global", "development_settings_enabled") == "1"
            val headsUp = shizuku.getSetting("global", "heads_up_notifications_enabled") != "0"
            val demo = shizuku.getSetting("global", "sysui_demo_allowed") == "1"

            val blacklistRaw = shizuku.getSetting("secure", "icon_blacklist").orEmpty()
            val blacklist = blacklistRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }.toSet()

            val densityOut = shizuku.exec("wm density").output
            var physDpi = "—"
            var overDpi = ""
            densityOut.lines().forEach { line ->
                if (line.contains("Physical density:", ignoreCase = true)) {
                    physDpi = line.substringAfter(":").trim()
                } else if (line.contains("Override density:", ignoreCase = true)) {
                    overDpi = line.substringAfter(":").trim()
                }
            }

            val minHz = shizuku.getSetting("system", "min_refresh_rate").orEmpty()
            val peakHz = shizuku.getSetting("system", "peak_refresh_rate").orEmpty()
            val stayOn = (shizuku.getSetting("global", "stay_on_while_plugged_in")?.toIntOrNull() ?: 0) > 0
            val lowPower = shizuku.getSetting("global", "low_power") == "1"

            _uiState.update {
                it.copy(
                    windowAnimScale = winScale,
                    transitionAnimScale = transScale,
                    animatorDurationScale = animScale,
                    showTouches = touches,
                    pointerLocation = pointer,
                    devOptionsEnabled = dev,
                    headsUpEnabled = headsUp,
                    demoModeAllowed = demo,
                    hiddenStatusIcons = blacklist,
                    physicalDensity = physDpi,
                    overrideDensity = overDpi,
                    minRefreshRate = minHz,
                    peakRefreshRate = peakHz,
                    stayOnPlugged = stayOn,
                    lowPowerMode = lowPower,
                    isBusy = false
                )
            }
        }
    }

    fun setAnimationScale(type: String, value: Float) {
        val formatted = String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
        _uiState.update {
            when (type) {
                "window_animation_scale" -> it.copy(windowAnimScale = value)
                "transition_animation_scale" -> it.copy(transitionAnimScale = value)
                "animator_duration_scale" -> it.copy(animatorDurationScale = value)
                else -> it
            }
        }
        viewModelScope.launch {
            shizuku.putSetting("global", type, formatted)
        }
    }

    fun setAllAnimations(value: Float) {
        val formatted = String.format(Locale.US, "%.2f", value).trimEnd('0').trimEnd('.')
        _uiState.update {
            it.copy(
                windowAnimScale = value,
                transitionAnimScale = value,
                animatorDurationScale = value
            )
        }
        viewModelScope.launch {
            shizuku.putSetting("global", "window_animation_scale", formatted)
            shizuku.putSetting("global", "transition_animation_scale", formatted)
            shizuku.putSetting("global", "animator_duration_scale", formatted)
            _toastEvent.emit("Все анимации установлены на ${formatted}x")
        }
    }

    fun toggleSystemSwitch(table: String, key: String, enabled: Boolean, onUpdate: (TunerUiState) -> TunerUiState) {
        _uiState.update(onUpdate)
        viewModelScope.launch {
            val ok = shizuku.putSetting(table, key, if (enabled) "1" else "0")
            if (!ok) _toastEvent.emit("Не удалось изменить $key")
        }
    }

    fun toggleStatusIcon(iconKey: String) {
        val current = _uiState.value.hiddenStatusIcons.toMutableSet()
        if (current.contains(iconKey)) current.remove(iconKey) else current.add(iconKey)
        _uiState.update { it.copy(hiddenStatusIcons = current) }

        viewModelScope.launch {
            if (current.isEmpty()) {
                shizuku.deleteSetting("secure", "icon_blacklist")
            } else {
                shizuku.putSetting("secure", "icon_blacklist", current.joinToString(","))
            }
        }
    }

    fun applyDensity(dpiInput: String) {
        val dpi = dpiInput.trim().toIntOrNull()
        if (dpi == null || dpi !in 120..1200) {
            viewModelScope.launch { _toastEvent.emit("Введите корректный DPI (120–1200)") }
            return
        }
        viewModelScope.launch {
            val res = shizuku.exec("wm density $dpi")
            if (res.isSuccess) {
                _uiState.update { it.copy(overrideDensity = dpi.toString()) }
                _toastEvent.emit("DPI изменён на $dpi")
            } else {
                _toastEvent.emit("Ошибка: ${res.output}")
            }
        }
    }

    fun resetDensity() {
        viewModelScope.launch {
            val res = shizuku.exec("wm density reset")
            if (res.isSuccess) {
                _uiState.update { it.copy(overrideDensity = "") }
                _toastEvent.emit("DPI сброшен к заводскому")
            }
        }
    }

    fun applyRefreshRate(minHz: String, peakHz: String) {
        viewModelScope.launch {
            if (minHz.isNotBlank()) shizuku.putSetting("system", "min_refresh_rate", minHz.trim())
            if (peakHz.isNotBlank()) shizuku.putSetting("system", "peak_refresh_rate", peakHz.trim())
            _uiState.update { it.copy(minRefreshRate = minHz.trim(), peakRefreshRate = peakHz.trim()) }
            _toastEvent.emit("Частота экрана обновлена")
        }
    }

    fun launchHiddenActivity(item: HiddenActivityItem) {
        viewModelScope.launch {
            for (cmd in item.commands) {
                val res = shizuku.exec(cmd)
                if (res.isSuccess && !res.output.contains("Error:", ignoreCase = true)
                    && !res.output.contains("Exception", ignoreCase = true)
                ) {
                    _toastEvent.emit("Запущено: ${item.title}")
                    return@launch
                }
            }
            _toastEvent.emit("Не найдено на данной прошивке (${item.title})")
        }
    }

    fun setStayOnWhilePlugged(enabled: Boolean) {
        _uiState.update { it.copy(stayOnPlugged = enabled) }
        viewModelScope.launch {
            shizuku.putSetting("global", "stay_on_while_plugged_in", if (enabled) "7" else "0")
        }
    }

    fun runQuickCommand(command: String, successMsg: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            val res = shizuku.exec(command)
            _uiState.update {
                it.copy(
                    isBusy = false,
                    shellOutput = "$ $command\n[exit=${res.exitCode}]\n${res.output.ifBlank { "(пусто)" }}"
                )
            }
            _toastEvent.emit(if (res.isSuccess) successMsg else "Ошибка (код ${res.exitCode})")
        }
    }

    fun runCustomShell(command: String) {
        if (command.isBlank()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            val res = shizuku.exec(command)
            _uiState.update {
                it.copy(
                    isBusy = false,
                    shellOutput = "$ $command\n[exit=${res.exitCode}]\n${res.output.ifBlank { "(выполнено без вывода)" }}"
                )
            }
        }
    }

    fun applyCustomSetting(table: String, key: String, value: String) {
        if (key.isBlank()) return
        viewModelScope.launch {
            val ok = if (value.isBlank()) {
                shizuku.deleteSetting(table, key.trim())
            } else {
                shizuku.putSetting(table, key.trim(), value.trim())
            }
            _toastEvent.emit(if (ok) "Настройка $table/$key обновлена" else "Ошибка записи настройки")
        }
    }
}

// ============================================================================
// 5. ИНТЕРФЕЙС (Jetpack Compose / Material You)
// ============================================================================

private enum class TunerTab(val label: String, val icon: ImageVector) {
    UI("Интерфейс", Icons.Rounded.Animation),
    DISPLAY("Экран", Icons.Rounded.DisplaySettings),
    HIDDEN("Меню", Icons.Rounded.Engineering),
    SYSTEM("Система", Icons.Rounded.Terminal)
}

private data class ShizukuBannerUi(
    val containerColor: Color,
    val title: String,
    val subtitle: String,
    val actionLabel: String?,
    val onAction: () -> Unit
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(viewModel: TunerViewModel) {
    val shizukuState by viewModel.shizukuState.collectAsStateWithLifecycle()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    var selectedTab by remember { mutableStateOf(TunerTab.UI) }

    LaunchedEffect(Unit) {
        viewModel.toastEvent.collect { message ->
            snackbarHostState.showSnackbar(message, duration = SnackbarDuration.Short)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("UISystem Tuner", fontWeight = FontWeight.Bold)
                        Text(
                            "com.kotik.UISystemTuner",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                actions = {
                    IconButton(onClick = {
                        viewModel.shizuku.refreshState()
                        if (shizukuState is ShizukuState.Connected) {
                            viewModel.loadCurrentParameters()
                        }
                    }) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "Обновить")
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                TunerTab.entries.forEach { tab ->
                    NavigationBarItem(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = { Text(tab.label) }
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snackbarHostState) }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            ShizukuStatusCard(
                state = shizukuState,
                onRequestPermission = { viewModel.shizuku.requestPermission() },
                onRefresh = { viewModel.shizuku.refreshState() },
                onOpenShizuku = { viewModel.openShizukuApp() }
            )

            if (uiState.isBusy) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            val isConnected = shizukuState is ShizukuState.Connected

            when (selectedTab) {
                TunerTab.UI -> UiTweaksTab(uiState, isConnected, viewModel)
                TunerTab.DISPLAY -> DisplayTab(uiState, isConnected, viewModel)
                TunerTab.HIDDEN -> HiddenMenusTab(isConnected, viewModel)
                TunerTab.SYSTEM -> SystemShellTab(uiState, isConnected, viewModel)
            }
        }
    }
}

@Composable
private fun ShizukuStatusCard(
    state: ShizukuState,
    onRequestPermission: () -> Unit,
    onRefresh: () -> Unit,
    onOpenShizuku: () -> Unit
) {
    val banner = when (state) {
        is ShizukuState.Connected -> {
            val mode = if (state.uid == 0) "Root (UID 0)" else "ADB Shell (UID ${state.uid})"
            ShizukuBannerUi(
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                title = "Shizuku подключен",
                subtitle = "Привилегии: $mode",
                actionLabel = null,
                onAction = {}
            )
        }
        ShizukuState.PermissionRequired -> ShizukuBannerUi(
            containerColor = MaterialTheme.colorScheme.tertiaryContainer,
            title = "Нужно разрешение Shizuku",
            subtitle = "Нажмите кнопку, чтобы предоставить доступ UISystem Tuner",
            actionLabel = "Разрешить",
            onAction = onRequestPermission
        )
        ShizukuState.Connecting -> ShizukuBannerUi(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            title = "Подключение к Shizuku...",
            subtitle = "Запуск привилегированного UserService",
            actionLabel = null,
            onAction = {}
        )
        ShizukuState.NotRunning -> ShizukuBannerUi(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            title = "Shizuku не запущен",
            subtitle = "Откройте Shizuku и запустите службу (ADB / Wi-Fi отладка)",
            actionLabel = "Открыть Shizuku",
            onAction = onOpenShizuku
        )
        ShizukuState.NotInstalled -> ShizukuBannerUi(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            title = "Shizuku не установлен",
            subtitle = "Для работы приложения требуется Shizuku",
            actionLabel = "Проверить",
            onAction = onRefresh
        )
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = banner.containerColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(banner.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(banner.subtitle, style = MaterialTheme.typography.bodySmall)
            }
            if (banner.actionLabel != null) {
                Spacer(Modifier.width(12.dp))
                FilledTonalButton(onClick = banner.onAction) {
                    Text(banner.actionLabel)
                }
            }
        }
    }
}

@Composable
private fun UiTweaksTab(
    uiState: TunerUiState,
    enabled: Boolean,
    viewModel: TunerViewModel
) {
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SectionCard("Масштаб анимаций") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(0f, 0.25f, 0.5f, 0.75f, 1.0f, 1.5f).forEach { preset ->
                        AssistChip(
                            onClick = { viewModel.setAllAnimations(preset) },
                            enabled = enabled,
                            label = { Text("${preset}x") }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                AnimationSlider(
                    title = "Анимация окон",
                    value = uiState.windowAnimScale,
                    enabled = enabled
                ) { viewModel.setAnimationScale("window_animation_scale", it) }

                AnimationSlider(
                    title = "Анимация переходов",
                    value = uiState.transitionAnimScale,
                    enabled = enabled
                ) { viewModel.setAnimationScale("transition_animation_scale", it) }

                AnimationSlider(
                    title = "Длительность аниматоров",
                    value = uiState.animatorDurationScale,
                    enabled = enabled
                ) { viewModel.setAnimationScale("animator_duration_scale", it) }
            }
        }

        item {
            SectionCard("Системные переключатели") {
                SwitchRow(
                    title = "Показывать нажатия",
                    subtitle = "system/show_touches",
                    checked = uiState.showTouches,
                    enabled = enabled
                ) { checked ->
                    viewModel.toggleSystemSwitch("system", "show_touches", checked) {
                        it.copy(showTouches = checked)
                    }
                }
                SwitchRow(
                    title = "Расположение указателя",
                    subtitle = "system/pointer_location",
                    checked = uiState.pointerLocation,
                    enabled = enabled
                ) { checked ->
                    viewModel.toggleSystemSwitch("system", "pointer_location", checked) {
                        it.copy(pointerLocation = checked)
                    }
                }
                SwitchRow(
                    title = "Всплывающие уведомления (Heads-up)",
                    subtitle = "global/heads_up_notifications_enabled",
                    checked = uiState.headsUpEnabled,
                    enabled = enabled
                ) { checked ->
                    viewModel.toggleSystemSwitch("global", "heads_up_notifications_enabled", checked) {
                        it.copy(headsUpEnabled = checked)
                    }
                }
                SwitchRow(
                    title = "Demo Mode статус-бара",
                    subtitle = "global/sysui_demo_allowed",
                    checked = uiState.demoModeAllowed,
                    enabled = enabled
                ) { checked ->
                    viewModel.toggleSystemSwitch("global", "sysui_demo_allowed", checked) {
                        it.copy(demoModeAllowed = checked)
                    }
                }
                SwitchRow(
                    title = "Режим разработчика",
                    subtitle = "global/development_settings_enabled",
                    checked = uiState.devOptionsEnabled,
                    enabled = enabled
                ) { checked ->
                    viewModel.toggleSystemSwitch("global", "development_settings_enabled", checked) {
                        it.copy(devOptionsEnabled = checked)
                    }
                }
            }
        }

        item {
            SectionCard("Скрыть иконки статус-бара (icon_blacklist)") {
                Text(
                    "Отметьте иконки, которые нужно скрыть из строки состояния:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                viewModel.statusBarIconsCatalog.forEach { (key, title) ->
                    val isHidden = uiState.hiddenStatusIcons.contains(key)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text("$title ($key)", style = MaterialTheme.typography.bodyMedium)
                        Checkbox(
                            checked = isHidden,
                            enabled = enabled,
                            onCheckedChange = { viewModel.toggleStatusIcon(key) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DisplayTab(
    uiState: TunerUiState,
    enabled: Boolean,
    viewModel: TunerViewModel
) {
    var dpiInput by remember(uiState.overrideDensity) { mutableStateOf(uiState.overrideDensity) }
    var minHzInput by remember(uiState.minRefreshRate) { mutableStateOf(uiState.minRefreshRate) }
    var peakHzInput by remember(uiState.peakRefreshRate) { mutableStateOf(uiState.peakRefreshRate) }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SectionCard("Плотность экрана (DPI)") {
                Text(
                    "Заводской DPI: ${uiState.physicalDensity} | Текущий: ${uiState.overrideDensity.ifBlank { "По умолчанию" }}",
                    style = MaterialTheme.typography.bodySmall
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = dpiInput,
                    onValueChange = { dpiInput = it },
                    label = { Text("Новый DPI (например, 420)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { viewModel.applyDensity(dpiInput) },
                        enabled = enabled
                    ) {
                        Text("Применить DPI")
                    }
                    OutlinedButton(
                        onClick = { viewModel.resetDensity() },
                        enabled = enabled
                    ) {
                        Text("Сбросить")
                    }
                }
            }
        }

        item {
            SectionCard("Частота обновления экрана (Гц)") {
                Text(
                    "Работает не на всех оболочках (лучше всего на AOSP / Pixel / OnePlus)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = minHzInput,
                        onValueChange = { minHzInput = it },
                        label = { Text("Min Hz (напр. 60)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = peakHzInput,
                        onValueChange = { peakHzInput = it },
                        label = { Text("Peak Hz (напр. 120)") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = { viewModel.applyRefreshRate(minHzInput, peakHzInput) },
                    enabled = enabled
                ) {
                    Text("Сохранить герцовку")
                }
            }
        }
    }
}

@Composable
private fun HiddenMenusTab(
    enabled: Boolean,
    viewModel: TunerViewModel
) {
    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(viewModel.hiddenActivities) { item ->
            Card(
                modifier = Modifier.fillMaxWidth(),
                onClick = { if (enabled) viewModel.launchHiddenActivity(item) },
                enabled = enabled
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(item.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
                        Spacer(Modifier.height(2.dp))
                        Text(
                            item.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(Icons.Rounded.PlayArrow, contentDescription = "Открыть")
                }
            }
        }
    }
}

@Composable
private fun SystemShellTab(
    uiState: TunerUiState,
    enabled: Boolean,
    viewModel: TunerViewModel
) {
    var shellCmd by remember { mutableStateOf("") }
    var settingTable by remember { mutableStateOf("global") }
    var settingKey by remember { mutableStateOf("") }
    var settingVal by remember { mutableStateOf("") }

    LazyColumn(
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            SectionCard("Энергосбережение и быстрые действия") {
                SwitchRow(
                    title = "Не выключать экран при зарядке",
                    subtitle = "global/stay_on_while_plugged_in = 7",
                    checked = uiState.stayOnPlugged,
                    enabled = enabled
                ) { viewModel.setStayOnWhilePlugged(it) }

                SwitchRow(
                    title = "Режим экономии энергии",
                    subtitle = "global/low_power",
                    checked = uiState.lowPowerMode,
                    enabled = enabled
                ) { checked ->
                    viewModel.toggleSystemSwitch("global", "low_power", checked) {
                        it.copy(lowPowerMode = checked)
                    }
                }

                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FilledTonalButton(
                        onClick = { viewModel.runQuickCommand("dumpsys deviceidle force-idle", "Doze активирован") },
                        enabled = enabled
                    ) { Text("Force Doze") }

                    FilledTonalButton(
                        onClick = { viewModel.runQuickCommand("dumpsys deviceidle unforce", "Doze снят") },
                        enabled = enabled
                    ) { Text("Unforce Doze") }

                    FilledTonalButton(
                        onClick = { viewModel.runQuickCommand("cmd package compile -m speed-profile -a", "Оптимизация запущена") },
                        enabled = enabled
                    ) { Text("ART Speed-Profile") }
                }
            }
        }

        item {
            SectionCard("Редактор Settings (global / secure / system)") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("global", "secure", "system").forEach { table ->
                        FilterChip(
                            selected = settingTable == table,
                            onClick = { settingTable = table },
                            label = { Text(table) }
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = settingKey,
                    onValueChange = { settingKey = it },
                    label = { Text("Ключ (например, animator_duration_scale)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(6.dp))
                OutlinedTextField(
                    value = settingVal,
                    onValueChange = { settingVal = it },
                    label = { Text("Значение (оставьте пустым для delete)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { viewModel.applyCustomSetting(settingTable, settingKey, settingVal) },
                        enabled = enabled
                    ) { Text("Применить") }
                    OutlinedButton(
                        onClick = {
                            viewModel.runCustomShell("settings get $settingTable ${settingKey.trim()}")
                        },
                        enabled = enabled && settingKey.isNotBlank()
                    ) { Text("Прочитать") }
                }
            }
        }

        item {
            SectionCard("Shizuku Shell Консоль") {
                OutlinedTextField(
                    value = shellCmd,
                    onValueChange = { shellCmd = it },
                    label = { Text("Shell команда (например, pm list packages -3)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = { viewModel.runCustomShell(shellCmd) },
                    enabled = enabled && shellCmd.isNotBlank()
                ) {
                    Text("Выполнить")
                }
                Spacer(Modifier.height(10.dp))
                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = uiState.shellOutput,
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(12.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun AnimationSlider(
    title: String,
    value: Float,
    enabled: Boolean,
    onValueChangeFinished: (Float) -> Unit
) {
    var sliderPos by remember(value) { mutableFloatStateOf(value) }
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                "${(sliderPos * 100).roundToInt() / 100f}x",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Bold
            )
        }
        Slider(
            value = sliderPos,
            onValueChange = { sliderPos = (it * 20).roundToInt() / 20f },
            onValueChangeFinished = { onValueChangeFinished(sliderPos) },
            valueRange = 0f..2.5f,
            enabled = enabled
        )
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(
            checked = checked,
            enabled = enabled,
            onCheckedChange = onCheckedChange
        )
    }
}