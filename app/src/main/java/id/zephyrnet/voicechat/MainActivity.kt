package id.zephyrnet.voicechat

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import id.zephyrnet.voicechat.audio.AecMode
import id.zephyrnet.voicechat.audio.AudioDeviceOption
import id.zephyrnet.voicechat.audio.AudioSettings
import id.zephyrnet.voicechat.audio.AudioSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val BackgroundDark = Color(0xFF101318)
private val SurfaceDark = Color(0xFF1B2028)
private val SurfaceVariantDark = Color(0xFF252C36)
private val PrimaryLime = Color(0xFFC7FF45)
private val TextPrimary = Color(0xFFF1F3EA)
private val TextSecondary = Color(0xFFAAB2BE)
private val ErrorColor = Color(0xFFFF6B6B)

class MainActivity : ComponentActivity() {

    private var pendingPairCode: String? = null
    private var pendingResume = false
    var pendingUpdate by mutableStateOf<UpdateChecker.ReleaseInfo?>(null)
    var updateProgress by mutableStateOf<Int?>(null)
    var updateError by mutableStateOf<String?>(null)
    private var pendingInstallInfo: UpdateChecker.ReleaseInfo? = null
    private var updateJob: Job? = null
    private val updateScope =
        CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { result ->

            val micGranted =
                result[Manifest.permission.RECORD_AUDIO] == true ||
                    ContextCompat.checkSelfPermission(
                        this,
                        Manifest.permission.RECORD_AUDIO
                    ) == PackageManager.PERMISSION_GRANTED

            val code = pendingPairCode
            val resume = pendingResume

            pendingPairCode = null
            pendingResume = false

            if (!micGranted) {
                Toast.makeText(
                    this,
                    "Izin microphone diperlukan",
                    Toast.LENGTH_LONG
                ).show()
                return@registerForActivityResult
            }

            when {
                code != null -> VoiceForegroundService.start(this, code)
                resume -> VoiceForegroundService.resumeSavedSession(this)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)

        setContent {
            ZephyrTheme {
                ZephyrApp(this)
            }
        }

        window.decorView.postDelayed({
            if (!isFinishing && !isDestroyed) {
                checkForUpdate(silent = true)
            }
        }, 1400)
    }

    override fun onResume() {
        super.onResume()
        val info = pendingInstallInfo
        if (info != null && UpdateChecker.canInstall(this)) {
            pendingInstallInfo = null
            startUpdateDownload(info)
        }
    }

    override fun onDestroy() {
        updateScope.cancel()
        super.onDestroy()
    }

    fun currentVersion(): String = UpdateChecker.currentVersion(this)

    private fun requestVoicePermissions(
        code: String? = null,
        resume: Boolean = false
    ) {
        val permissions = mutableListOf<String>()

        if (
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            permissions += Manifest.permission.RECORD_AUDIO
        }

        if (
            Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            permissions += Manifest.permission.POST_NOTIFICATIONS
        }

        if (
            Build.VERSION.SDK_INT >= 31 &&
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            permissions += Manifest.permission.BLUETOOTH_CONNECT
        }

        if (permissions.isEmpty()) {
            when {
                code != null -> VoiceForegroundService.start(this, code)
                resume -> VoiceForegroundService.resumeSavedSession(this)
            }
        } else {
            pendingPairCode = code
            pendingResume = resume
            permissionLauncher.launch(permissions.toTypedArray())
        }
    }

    fun connectVoice(code: String) {
        if (code.trim().length < 6) {
            Toast.makeText(
                this,
                "Masukkan kode pairing yang valid",
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        requestVoicePermissions(code = code.trim())
    }

    fun resumeVoice() {
        requestVoicePermissions(resume = true)
    }

    fun openOverlaySettings() {
        if (
            Build.VERSION.SDK_INT >= 23 &&
            !Settings.canDrawOverlays(this)
        ) {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
            )
        } else {
            VoiceForegroundService.command(
                this,
                VoiceForegroundService.ACTION_SHOW_OVERLAY
            )
        }
    }

    fun reloadAudioSettings() {
        VoiceForegroundService.command(
            this,
            VoiceForegroundService.ACTION_RELOAD_AUDIO_SETTINGS
        )
    }

    fun checkForUpdate(silent: Boolean) {
        if (updateJob?.isActive == true) return

        updateJob = updateScope.launch {
            val current = currentVersion()
            val info = UpdateChecker.checkLatest(current)

            if (info == null) {
                if (!silent) {
                    Toast.makeText(
                        this@MainActivity,
                        "Anda sudah memakai versi terbaru",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return@launch
            }

            pendingUpdate = info
            updateProgress = null
            updateError = null
        }
    }

    fun dismissUpdate() {
        pendingUpdate = null
        updateProgress = null
        updateError = null
    }

    fun startUpdateDownload() {
        val info = pendingUpdate ?: return

        if (!UpdateChecker.canInstall(this)) {
            pendingInstallInfo = info
            UpdateChecker.openInstallPermission(this)
            Toast.makeText(
                this,
                "Izinkan install dari aplikasi ini lalu kembali",
                Toast.LENGTH_LONG
            ).show()
            return
        }

        pendingUpdate = null
        startUpdateDownload(info)
    }

    private fun startUpdateDownload(info: UpdateChecker.ReleaseInfo) {
        updateProgress = 0
        updateError = null

        updateJob = updateScope.launch {
            val file = UpdateChecker.downloadApk(
                this@MainActivity,
                info
            ) { pct ->
                updateProgress = pct
            }

            updateProgress = null

            if (file == null) {
                updateError = "Gagal mengunduh update"
                return@launch
            }

            val launched = UpdateChecker.installApk(this@MainActivity, file)
            if (!launched) {
                pendingInstallInfo = info
            }
        }
    }
}

@Composable
private fun ZephyrTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = PrimaryLime,
            onPrimary = Color(0xFF17200E),
            background = BackgroundDark,
            onBackground = TextPrimary,
            surface = SurfaceDark,
            onSurface = TextPrimary,
            surfaceVariant = SurfaceVariantDark,
            onSurfaceVariant = TextSecondary,
            error = ErrorColor
        ),
        content = content
    )
}

@Composable
private fun ZephyrSplash() {
    var scale by remember { mutableFloatStateOf(0.7f) }
    var alpha by remember { mutableFloatStateOf(0f) }

    LaunchedEffect(Unit) {
        animate(
            initialValue = 0f,
            targetValue = 1f,
            animationSpec = spring(dampingRatio = 0.6f, stiffness = 500f)
        ) { value, _ -> alpha = value }

        animate(
            initialValue = 0.7f,
            targetValue = 1f,
            animationSpec = spring(dampingRatio = 0.5f, stiffness = 300f)
        ) { value, _ -> scale = value }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(BackgroundDark),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.graphicsLayer {
                scaleX = scale
                scaleY = scale
                this.alpha = alpha
            }
        ) {
            Image(
                painter = painterResource(R.drawable.logo),
                contentDescription = null,
                modifier = Modifier.size(128.dp)
            )
            Spacer(Modifier.height(24.dp))
            Text(
                "ZEPHYR VOICE",
                color = PrimaryLime,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 4.sp
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "MINECRAFT COMPANION",
                color = TextSecondary,
                fontSize = 11.sp,
                letterSpacing = 2.sp
            )
        }
        CircularProgressIndicator(
            color = PrimaryLime,
            strokeWidth = 2.dp,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 64.dp)
                .size(28.dp)
        )
    }
}

@Composable
private fun ZephyrApp(activity: MainActivity) {
    var showSplash by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        delay(1400)
        showSplash = false
    }

    if (showSplash) {
        ZephyrSplash()
        return
    }

    var selectedTab by remember { mutableIntStateOf(0) }
    var pairCode by remember { mutableStateOf("") }
    val state by VoiceForegroundService.state.collectAsState()
    val pendingUpdate = activity.pendingUpdate
    if (pendingUpdate != null) {
        UpdateDialog(
            info = pendingUpdate,
            progress = activity.updateProgress,
            error = activity.updateError,
            onDownload = { activity.startUpdateDownload() },
            onDismiss = { activity.dismissUpdate() }
        )
    }

    val prog = activity.updateProgress
    val err = activity.updateError
    if (pendingUpdate == null && (prog != null || err != null)) {
        UpdateProgressDialog(
            progress = prog,
            error = err,
            onDismiss = { activity.dismissUpdate() }
        )
    }

    Scaffold(
        containerColor = BackgroundDark,
        bottomBar = {
            NavigationBar(
                containerColor = SurfaceDark,
                contentColor = TextPrimary
            ) {
                val tabs = listOf("Home", "Pair", "Voice", "Settings")
                val symbols = listOf("⌂", "⌗", "♫", "⚙")

                tabs.forEachIndexed { index, label ->
                    NavigationBarItem(
                        selected = selectedTab == index,
                        onClick = { selectedTab = index },
                        icon = { Text(symbols[index], fontSize = 22.sp) },
                        label = { Text(label, fontSize = 11.sp) },
                        colors = NavigationBarItemDefaults.colors(
                            selectedIconColor = PrimaryLime,
                            selectedTextColor = PrimaryLime,
                            indicatorColor = SurfaceVariantDark,
                            unselectedIconColor = TextSecondary,
                            unselectedTextColor = TextSecondary
                        )
                    )
                }
            }
        }
    ) { padding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            TopBar(state.connected)

            Column(
                Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp)
                    .padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp)
            ) {
                when (selectedTab) {
                    0 -> HomePage(
                        state = state,
                        onPair = { selectedTab = 1 },
                        onVoice = { selectedTab = 2 },
                        onResume = { activity.resumeVoice() }
                    )

                    1 -> PairPage(
                        code = pairCode,
                        onCodeChange = { pairCode = it },
                        onConnect = { activity.connectVoice(pairCode) }
                    )

                    2 -> VoicePage(
                        state = state,
                        onMute = {
                            VoiceForegroundService.command(
                                activity,
                                VoiceForegroundService.ACTION_MUTE
                            )
                        },
                        onDeafen = {
                            VoiceForegroundService.command(
                                activity,
                                VoiceForegroundService.ACTION_DEAFEN
                            )
                        },
                        onSelectInput = { id ->
                            VoiceForegroundService.command(
                                activity,
                                VoiceForegroundService.ACTION_SELECT_INPUT,
                                id
                            )
                        },
                        onSelectOutput = { id ->
                            VoiceForegroundService.command(
                                activity,
                                VoiceForegroundService.ACTION_SELECT_OUTPUT,
                                id
                            )
                        },
                        onTestSpeaker = {
                            VoiceForegroundService.command(
                                activity,
                                VoiceForegroundService.ACTION_TEST_SPEAKER
                            )
                        },
                        onOverlay = {
                            activity.openOverlaySettings()
                        },
                        onDisconnect = {
                            VoiceForegroundService.command(
                                activity,
                                VoiceForegroundService.ACTION_DISCONNECT
                            )
                        },
                        onLeaveSession = {
                            VoiceForegroundService.command(
                                activity,
                                VoiceForegroundService.ACTION_LEAVE_SESSION
                            )
                        }
                    )

                    else -> SettingsPage(
                        activity = activity,
                        onCheckUpdate = {
                            activity.checkForUpdate(silent = false)
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun UpdateDialog(
    info: UpdateChecker.ReleaseInfo,
    progress: Int?,
    error: String?,
    onDownload: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = { if (progress == null) onDismiss() },
        containerColor = SurfaceDark,
        titleContentColor = TextPrimary,
        textContentColor = TextSecondary,
        title = { Text("Update ${info.version} tersedia") },
        text = {
            Column {
                Column(
                    modifier = Modifier
                        .heightIn(max = 320.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    MarkdownReleaseNotes(
                        info.notes.takeIf { it.isNotBlank() }
                            ?: "Versi baru tersedia."
                    )
                }
                Spacer(Modifier.height(12.dp))
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                        color = PrimaryLime,
                        trackColor = SurfaceVariantDark
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Mengunduh… $progress%",
                        fontSize = 12.sp,
                        color = TextSecondary
                    )
                }
                if (error != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(error, fontSize = 12.sp, color = ErrorColor)
                }
            }
        },
        confirmButton = {
            if (progress == null) {
                TextButton(onClick = onDownload) {
                    Text("DOWNLOAD", color = PrimaryLime)
                }
            }
        },
        dismissButton = {
            if (progress == null) {
                TextButton(onClick = onDismiss) {
                    Text("NANTI", color = TextSecondary)
                }
            }
        }
    )
}

@Composable
private fun MarkdownReleaseNotes(markdown: String) {
    val rendered = remember(markdown) {
        buildAnnotatedString {
            markdown.lines().forEachIndexed { index, rawLine ->
                val line = rawLine.trimEnd()
                val trimmed = line.trimStart()
                val heading = trimmed.startsWith("#")
                val bullet = trimmed.startsWith("- ") || trimmed.startsWith("* ")
                val numbered = Regex("^\\d+\\. ").containsMatchIn(trimmed)
                val content = when {
                    heading -> trimmed.dropWhile { it == '#' }.trim()
                    bullet -> "• " + trimmed.drop(2)
                    numbered -> trimmed
                    else -> trimmed
                }
                if (content.isNotEmpty()) {
                    if (heading) {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = TextPrimary)) {
                            append(content)
                        }
                    } else {
                        appendInlineMarkdown(this, content)
                    }
                }
                if (index != markdown.lines().lastIndex) append("\n")
            }
        }
    }
    Text(
        rendered,
        fontSize = 13.sp,
        lineHeight = 19.sp,
        color = TextSecondary
    )
}

private fun appendInlineMarkdown(
    builder: AnnotatedString.Builder,
    text: String
) {
    val token = Regex("\\*\\*(.+?)\\*\\*|\\*(.+?)\\*|`(.+?)`|\\[(.+?)\\]\\((.+?)\\)")
    var cursor = 0
    token.findAll(text).forEach { match ->
        if (match.range.first > cursor) {
            builder.append(text.substring(cursor, match.range.first))
        }
        when {
            match.groupValues[1].isNotEmpty() ->
                builder.withStyle(SpanStyle(fontWeight = FontWeight.Bold)) {
                    append(match.groupValues[1])
                }
            match.groupValues[2].isNotEmpty() ->
                builder.withStyle(SpanStyle(fontStyle = FontStyle.Italic)) {
                    append(match.groupValues[2])
                }
            match.groupValues[3].isNotEmpty() ->
                builder.withStyle(SpanStyle(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)) {
                    append(match.groupValues[3])
                }
            match.groupValues[4].isNotEmpty() -> builder.append(match.groupValues[4])
        }
        cursor = match.range.last + 1
    }
    if (cursor < text.length) builder.append(text.substring(cursor))
}

@Composable
private fun UpdateProgressDialog(
    progress: Int?,
    error: String?,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = { if (error != null) onDismiss() },
        containerColor = SurfaceDark,
        titleContentColor = TextPrimary,
        textContentColor = TextSecondary,
        title = {
            Text(
                if (error != null) "Update gagal"
                else "Mengunduh update…"
            )
        },
        text = {
            Column {
                if (progress != null) {
                    LinearProgressIndicator(
                        progress = { progress / 100f },
                        modifier = Modifier.fillMaxWidth(),
                        color = PrimaryLime,
                        trackColor = SurfaceVariantDark
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("$progress%", fontSize = 12.sp)
                }
                if (error != null) {
                    Text(error, color = ErrorColor, fontSize = 13.sp)
                }
            }
        },
        confirmButton = {
            if (error != null) {
                TextButton(onClick = onDismiss) {
                    Text("TUTUP", color = PrimaryLime)
                }
            }
        }
    )
}

@Composable
private fun TopBar(connected: Boolean) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 18.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Image(
            painter = painterResource(R.drawable.logo),
            contentDescription = "Zephyr VoiceChat Logo",
            modifier = Modifier.size(48.dp),
            contentScale = ContentScale.Fit
        )

        Spacer(Modifier.width(12.dp))

        Column(Modifier.weight(1f)) {
            Text(
                "Zephyr Voice",
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                "MINECRAFT COMPANION",
                fontSize = 10.sp,
                color = TextSecondary,
                letterSpacing = 1.2.sp
            )
        }

        Surface(
            color = if (connected) Color(0xFF24351C)
            else SurfaceVariantDark,
            shape = RoundedCornerShape(50)
        ) {
            Row(
                Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "●",
                    color = if (connected) PrimaryLime else TextSecondary,
                    fontSize = 9.sp
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    if (connected) "LIVE" else "OFFLINE",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    color = if (connected) PrimaryLime else TextSecondary
                )
            }
        }
    }
}

@Composable
private fun HomePage(
    state: VoiceUiState,
    onPair: () -> Unit,
    onVoice: () -> Unit,
    onResume: () -> Unit
) {
    Spacer(Modifier.height(8.dp))

    Text(
        "Your voice,\nyour world.",
        fontSize = 34.sp,
        lineHeight = 39.sp,
        fontWeight = FontWeight.Bold
    )
    Text(
        "Stay connected to your Minecraft world.",
        color = TextSecondary,
        fontSize = 14.sp
    )

    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("CONNECTION", color = TextSecondary, fontSize = 11.sp)

            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (state.connected) "Connected" else "Not connected",
                    Modifier.weight(1f),
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    if (state.connected) "●" else "○",
                    color = if (state.connected) PrimaryLime
                    else TextSecondary,
                    fontSize = 22.sp
                )
            }

            Text(state.status, color = TextSecondary, fontSize = 13.sp)

            HorizontalDivider(color = SurfaceVariantDark)

            Text(
                state.player,
                color = TextPrimary,
                fontWeight = FontWeight.Medium
            )
        }
    }

    PrimaryButton(
        text = if (state.connected) "OPEN VOICE CONTROLS"
        else "PAIR MINECRAFT",
        onClick = if (state.connected) onVoice else onPair
    )

    if (!state.connected) {
        OutlinedButton(
            onClick = onResume,
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
            shape = RoundedCornerShape(16.dp)
        ) {
            Text("RESUME SAVED SESSION")
        }
    }

    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(18.dp)) {
            Text("AUDIO ENGINE", color = TextSecondary, fontSize = 11.sp)
            Spacer(Modifier.height(8.dp))
            Text(
                if (state.audioActive) "Audio is running"
                else "Waiting for connection",
                fontWeight = FontWeight.Bold,
                fontSize = 18.sp
            )
            Text(
                "48 kHz · Mono · PCM 16-bit",
                color = TextSecondary,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun PairPage(
    code: String,
    onCodeChange: (String) -> Unit,
    onConnect: () -> Unit
) {
    PageHeading(
        "Pair Minecraft",
        "Enter the one-time pairing code from your Minecraft server."
    )

    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text("PAIRING CODE", color = TextSecondary, fontSize = 11.sp)

            OutlinedTextField(
                value = code,
                onValueChange = {
                    onCodeChange(
                        it.uppercase()
                            .filter { c -> c.isLetterOrDigit() }
                            .take(10)
                    )
                },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("ABC123") },
                singleLine = true,
                shape = RoundedCornerShape(14.dp)
            )

            PrimaryButton(
                text = "CONNECT TO GATEWAY",
                onClick = onConnect
            )

            Text(
                "Gateway: ${VoiceGatewayClient.GATEWAY_URL}",
                color = TextSecondary,
                fontSize = 10.sp
            )
        }
    }
}

@Composable
private fun VoicePage(
    state: VoiceUiState,
    onMute: () -> Unit,
    onDeafen: () -> Unit,
    onSelectInput: (Int) -> Unit,
    onSelectOutput: (Int) -> Unit,
    onTestSpeaker: () -> Unit,
    onOverlay: () -> Unit,
    onDisconnect: () -> Unit,
    onLeaveSession: () -> Unit
) {
    PageHeading(
        "Voice controls",
        "Manage your microphone and audio output."
    )

    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("PLAYER", color = TextSecondary, fontSize = 11.sp)
            Text(
                state.player,
                fontSize = 21.sp,
                fontWeight = FontWeight.Bold
            )
            Text(state.status, color = TextSecondary, fontSize = 13.sp)
            HorizontalDivider(color = SurfaceVariantDark)

            SettingRow(
                "Microphone",
                if (state.muted) "Muted" else "Active",
                if (state.muted) "MIC OFF" else "MIC ON",
                onMute
            )
            SettingRow(
                "Speaker",
                if (state.deafened) "Disabled" else "Active",
                if (state.deafened) "AUDIO OFF" else "AUDIO ON",
                onDeafen
            )
        }
    }

    DeviceSelector(
        title = "MICROPHONE INPUT",
        devices = state.inputDevices,
        selectedId = state.selectedInputId,
        enabled = state.connected && state.audioActive,
        emptyLabel = "No microphone detected",
        onSelected = onSelectInput
    )

    DeviceSelector(
        title = "SPEAKER OUTPUT",
        devices = state.outputDevices,
        selectedId = state.selectedOutputId,
        enabled = state.connected && state.audioActive,
        emptyLabel = "No speaker detected",
        onSelected = onSelectOutput
    )

    PrimaryButton(
        text = "TEST SPEAKER",
        onClick = onTestSpeaker,
        enabled = state.connected && state.audioActive
    )

    PrimaryButton(
        text = "SHOW FLOATING CONTROLS",
        onClick = onOverlay,
        enabled = true
    )

    OutlinedButton(
        onClick = onDisconnect,
        enabled = state.connected,
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp),
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = ErrorColor
        )
    ) {
        Text("DISCONNECT · KEEP SESSION", fontWeight = FontWeight.Bold)
    }

    OutlinedButton(
        onClick = onLeaveSession,
        enabled = state.connected,
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp),
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = ErrorColor
        )
    ) {
        Text("LEAVE SESSION", fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun DeviceSelector(
    title: String,
    devices: List<AudioDeviceOption>,
    selectedId: Int?,
    enabled: Boolean,
    emptyLabel: String,
    onSelected: (Int) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    val selected = devices.firstOrNull { it.id == selectedId }
        ?: devices.firstOrNull()

    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(
                title,
                color = TextSecondary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )

            Box {
                OutlinedButton(
                    onClick = { expanded = true },
                    enabled = enabled && devices.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        selected?.label ?: emptyLabel,
                        modifier = Modifier.weight(1f),
                        color = TextPrimary
                    )
                    Text("▾", color = PrimaryLime)
                }

                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false }
                ) {
                    devices.forEach { device ->
                        DropdownMenuItem(
                            text = { Text(device.label) },
                            onClick = {
                                expanded = false
                                onSelected(device.id)
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingRow(
    title: String,
    subtitle: String,
    button: String,
    onClick: () -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontWeight = FontWeight.Bold)
            Text(subtitle, color = TextSecondary, fontSize = 12.sp)
        }
        FilledTonalButton(
            onClick = onClick,
            shape = RoundedCornerShape(12.dp)
        ) {
            Text(button, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun SettingsPage(
    activity: MainActivity,
    onCheckUpdate: () -> Unit
) {
    PageHeading(
        "Settings",
        "Configure your Zephyr companion."
    )

    MicrophoneSettingsCard(activity)

    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("FLOATING WINDOW", fontWeight = FontWeight.Bold)
            Text(
                "Allow Zephyr to display floating controls over Minecraft.",
                color = TextSecondary,
                fontSize = 13.sp
            )
            PrimaryButton(
                text = "OVERLAY PERMISSION",
                onClick = { activity.openOverlaySettings() }
            )
        }
    }

    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("UPDATE", fontWeight = FontWeight.Bold)
            Text(
                "Versi terpasang: ${activity.currentVersion()}",
                color = TextSecondary,
                fontSize = 13.sp
            )
            Text(
                "Cek pembaruan dari GitHub. Jika setuju, APK diunduh langsung di dalam aplikasi.",
                color = TextSecondary,
                fontSize = 12.sp
            )
            PrimaryButton(
                text = "CHECK FOR UPDATES",
                onClick = onCheckUpdate
            )
        }
    }

    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(18.dp)) {
            Text("ABOUT", fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text(
                "Zephyr VoiceChat Client",
                color = TextSecondary
            )
            Text(
                "Android native · Material Design 3 · v${activity.currentVersion()}",
                color = TextSecondary,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
private fun MicrophoneSettingsCard(activity: MainActivity) {
    val context = LocalContext.current
    var settings by remember {
        mutableStateOf(AudioSettingsStore.load(context))
    }
    var showNoiseWarning by remember { mutableStateOf(false) }
    var pendingAecMode by remember { mutableStateOf<AecMode?>(null) }

    fun update(s: AudioSettings) {
        settings = s
        AudioSettingsStore.save(context, s)
        activity.reloadAudioSettings()
    }

    Surface(
        color = SurfaceDark,
        shape = RoundedCornerShape(22.dp),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text("MICROPHONE", fontWeight = FontWeight.Bold)
            Text(
                "Adjust sensitivity, noise filter, and echo cancellation. " +
                    "AEC mode change requires reconnect to apply.",
                color = TextSecondary,
                fontSize = 12.sp
            )

            Text(
                "Mic gain: ${"%.2f".format(settings.micGain)}×",
                color = TextPrimary,
                fontSize = 13.sp
            )
            Slider(
                value = settings.micGain,
                onValueChange = { update(settings.copy(micGain = it)) },
                valueRange = 0.5f..2.0f,
                steps = 14,
                colors = SliderDefaults.colors(
                    thumbColor = PrimaryLime,
                    activeTrackColor = PrimaryLime,
                    inactiveTrackColor = SurfaceVariantDark
                )
            )
            Text(
                "Lower = quieter mic. Higher = louder mic (may pick up more noise).",
                color = TextSecondary,
                fontSize = 11.sp
            )

            Text(
                "Mic threshold: ${"%.3f".format(settings.micThreshold)}",
                color = TextPrimary,
                fontSize = 13.sp
            )
            Slider(
                value = settings.micThreshold,
                onValueChange = { update(settings.copy(micThreshold = it)) },
                valueRange = 0.001f..0.150f,
                steps = 148,
                colors = SliderDefaults.colors(
                    thumbColor = PrimaryLime,
                    activeTrackColor = PrimaryLime,
                    inactiveTrackColor = SurfaceVariantDark
                )
            )
            Text(
                "Audio di bawah batas ini diabaikan. Atur saat diam lalu bicara normal; setiap mikrofon punya level berbeda.",
                color = TextSecondary,
                fontSize = 11.sp
            )

            HorizontalDivider(color = SurfaceVariantDark)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Noise gate", fontWeight = FontWeight.Bold)
                    Text(
                        if (settings.noiseGateEnabled) "Filter background noise"
                        else "Disabled (raw microphone)",
                        color = TextSecondary,
                        fontSize = 12.sp
                    )
                }
                Switch(
                    checked = settings.noiseGateEnabled,
                    onCheckedChange = {
                        if (it) showNoiseWarning = true
                        else update(settings.copy(noiseGateEnabled = false))
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = PrimaryLime,
                        checkedTrackColor = SurfaceVariantDark
                    )
                )
            }

            if (settings.noiseGateEnabled) {
                Text(
                    "Threshold: ${"%.3f".format(settings.noiseGateThreshold)}",
                    color = TextPrimary,
                    fontSize = 13.sp
                )
                Slider(
                    value = settings.noiseGateThreshold,
                    onValueChange = {
                        update(settings.copy(noiseGateThreshold = it))
                    },
                    valueRange = 0.005f..0.10f,
                    steps = 18,
                    colors = SliderDefaults.colors(
                        thumbColor = PrimaryLime,
                        activeTrackColor = PrimaryLime,
                        inactiveTrackColor = SurfaceVariantDark
                    )
                )
                Text(
                    "Lower = more sensitive (picks up quiet voice + noise). " +
                        "Higher = filters more noise but may cut soft voice.",
                    color = TextSecondary,
                    fontSize = 11.sp
                )
            }

            HorizontalDivider(color = SurfaceVariantDark)
            Text(
                "AEC mode (requires reconnect)",
                color = TextPrimary,
                fontSize = 13.sp
            )

            var expanded by remember { mutableStateOf(false) }
            val aecLabels = mapOf(
                AecMode.AUTO to "Auto (HW → SW → Half-duplex)",
                AecMode.HARDWARE to "Hardware only",
                AecMode.SOFTWARE to "Software (NLMS)",
                AecMode.HALF_DUPLEX to "Half-duplex (mute during play)",
                AecMode.OFF to "Off (for headset users)"
            )
            Box {
                OutlinedButton(
                    onClick = { expanded = true },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        aecLabels[settings.aecMode] ?: settings.aecMode.name,
                        modifier = Modifier.weight(1f),
                        color = TextPrimary
                    )
                    Text("▾", color = PrimaryLime)
                }
                DropdownMenu(
                    expanded = expanded,
                    onDismissRequest = { expanded = false }
                ) {
                    AecMode.values().forEach { mode ->
                        DropdownMenuItem(
                            text = { Text(aecLabels[mode] ?: mode.name) },
                            onClick = {
                                expanded = false
                                if (mode == AecMode.OFF) {
                                    update(settings.copy(aecMode = mode))
                                } else {
                                    pendingAecMode = mode
                                }
                            }
                        )
                    }
                }
            }

            if (settings.aecMode == AecMode.SOFTWARE ||
                settings.aecMode == AecMode.AUTO
            ) {
                Text(
                    "Software AEC delay: ${settings.softwareAecDelayMs} ms",
                    color = TextPrimary,
                    fontSize = 13.sp
                )
                Slider(
                    value = settings.softwareAecDelayMs.toFloat(),
                    onValueChange = {
                        update(settings.copy(softwareAecDelayMs = it.toInt()))
                    },
                    valueRange = 50f..300f,
                    steps = 24,
                    colors = SliderDefaults.colors(
                        thumbColor = PrimaryLime,
                        activeTrackColor = PrimaryLime,
                        inactiveTrackColor = SurfaceVariantDark
                    )
                )
                Text(
                    "How long between speaker output and mic pickup. " +
                        "If echo still bleeds, increase this by 20–50 ms at a time.",
                    color = TextSecondary,
                    fontSize = 11.sp
                )
            }

            if (settings.aecMode == AecMode.HALF_DUPLEX) {
                Text(
                    "Half-duplex tail: ${settings.halfDuplexTailMs} ms",
                    color = TextPrimary,
                    fontSize = 13.sp
                )
                Slider(
                    value = settings.halfDuplexTailMs.toFloat(),
                    onValueChange = {
                        update(settings.copy(halfDuplexTailMs = it.toInt()))
                    },
                    valueRange = 50f..300f,
                    steps = 24,
                    colors = SliderDefaults.colors(
                        thumbColor = PrimaryLime,
                        activeTrackColor = PrimaryLime,
                        inactiveTrackColor = SurfaceVariantDark
                    )
                )
            }

            HorizontalDivider(color = SurfaceVariantDark)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Auto gain (AGC)", fontWeight = FontWeight.Bold)
                    Text(
                        "Boost quiet voice. Often makes mic too sensitive — " +
                            "enable only if mic volume is too low.",
                        color = TextSecondary,
                        fontSize = 11.sp
                    )
                }
                Switch(
                    checked = settings.agcEnabled,
                    onCheckedChange = {
                        update(settings.copy(agcEnabled = it))
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = PrimaryLime,
                        checkedTrackColor = SurfaceVariantDark
                    )
                )
            }
        }
    }

    if (showNoiseWarning) {
        AlertDialog(
            onDismissRequest = { showNoiseWarning = false },
            containerColor = SurfaceDark,
            title = { Text("Aktifkan noise gate?") },
            text = {
                Text(
                    "Noise gate dapat memotong suara pelan jika threshold terlalu tinggi. Sebaiknya gunakan microphone external atau headset agar suara tidak terlalu kecil.",
                    color = TextSecondary
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showNoiseWarning = false
                    update(settings.copy(noiseGateEnabled = true))
                }) { Text("AKTIFKAN", color = PrimaryLime) }
            },
            dismissButton = {
                TextButton(onClick = { showNoiseWarning = false }) {
                    Text("BATAL", color = TextSecondary)
                }
            }
        )
    }

    pendingAecMode?.let { mode ->
        AlertDialog(
            onDismissRequest = { pendingAecMode = null },
            containerColor = SurfaceDark,
            title = { Text("Aktifkan AEC?") },
            text = {
                Text(
                    "AEC dapat membantu mengurangi echo, tetapi pada beberapa perangkat dapat membuat suara lebih kecil. Sebaiknya gunakan microphone external atau headset. Perubahan mode AEC memerlukan restart audio/reconnect.",
                    color = TextSecondary
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    update(settings.copy(aecMode = mode))
                    pendingAecMode = null
                }) { Text("LANJUTKAN", color = PrimaryLime) }
            },
            dismissButton = {
                TextButton(onClick = { pendingAecMode = null }) {
                    Text("BATAL", color = TextSecondary)
                }
            }
        )
    }
}

@Composable
private fun PageHeading(
    title: String,
    subtitle: String
) {
    Spacer(Modifier.height(10.dp))
    Text(
        title,
        fontSize = 28.sp,
        fontWeight = FontWeight.Bold
    )
    Text(
        subtitle,
        color = TextSecondary,
        fontSize = 14.sp
    )
}

@Composable
private fun PrimaryButton(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier
            .fillMaxWidth()
            .height(54.dp),
        shape = RoundedCornerShape(16.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = PrimaryLime,
            contentColor = Color(0xFF17200E),
            disabledContainerColor = SurfaceVariantDark,
            disabledContentColor = TextSecondary
        )
    ) {
        Text(
            text,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.5.sp
        )
    }
}