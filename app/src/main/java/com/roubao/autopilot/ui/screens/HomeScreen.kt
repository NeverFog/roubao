package com.roubao.autopilot.ui.screens

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Hearing
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.roubao.autopilot.agent.AgentState
import com.roubao.autopilot.data.ASR_PROVIDER_LOCAL
import com.roubao.autopilot.data.ASR_PROVIDER_VOLC
import com.roubao.autopilot.data.DEFAULT_WAKE_WORD
import com.roubao.autopilot.ui.theme.BaoziTheme
import com.roubao.autopilot.ui.theme.Primary
import com.roubao.autopilot.ui.theme.Secondary
import com.roubao.autopilot.voice.SpeechOutput
import com.roubao.autopilot.voice.VoiceController
import com.roubao.autopilot.voice.VoiceDraft
import com.roubao.autopilot.voice.VoiceState
import kotlinx.coroutines.launch

/**
 * 预设命令
 */
data class PresetCommand(
    val icon: String,
    val title: String,
    val command: String
)

val presetCommands = listOf(
    PresetCommand("🍔", "点汉堡", "帮我点个附近好吃的汉堡"),
    PresetCommand("📕", "发小红书", "帮我发一条小红书，内容是今日份好心情"),
    PresetCommand("📺", "刷B站", "打开B站搜索肉包，找到第一个视频点个赞"),
    PresetCommand("✈️", "旅游攻略", "用小美帮我查一下三亚旅游攻略"),
    PresetCommand("🎵", "听音乐", "打开网易云音乐播放每日推荐"),
    PresetCommand("🛒", "点外卖", "帮我在美团点一份猪脚饭")
)

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun HomeScreen(
    agentState: AgentState?,
    logs: List<String>,
    onExecute: (String) -> Unit,
    onStop: () -> Unit,
    shizukuAvailable: Boolean,
    currentModel: String = "",
    onRefreshShizuku: () -> Unit = {},
    onShizukuRequired: () -> Unit = {},
    isExecuting: Boolean = false,
    asrApiKey: String = "",
    asrProvider: String = ASR_PROVIDER_LOCAL,
    wakeWord: String = DEFAULT_WAKE_WORD,
    wakeEnabled: Boolean = false,
    onUpdateWakeEnabled: (Boolean) -> Unit = {},
    ttsEnabled: Boolean = true,
    onUpdateTtsEnabled: (Boolean) -> Unit = {}
) {
    val colors = BaoziTheme.colors
    var inputText by remember { mutableStateOf("") }
    // 使用 isExecuting 或 agentState?.isRunning 来判断是否运行中
    val isRunning = isExecuting || agentState?.isRunning == true
    val listState = rememberLazyListState()
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val voiceController = remember { VoiceController(context.applicationContext) }
    val voiceState by voiceController.state.collectAsState()
    val voiceDraft = remember { VoiceDraft() }
    var pendingVoiceAction by remember { mutableStateOf<String?>(null) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val action = pendingVoiceAction
        pendingVoiceAction = null
        when (action) {
            "single" -> {
                if (granted) {
                    voiceController.start(asrApiKey, asrProvider)
                } else {
                    voiceController.setError("需要麦克风权限才能使用语音输入")
                }
            }
            "wake" -> {
                if (granted) {
                    onUpdateWakeEnabled(true)
                } else {
                    voiceController.setError("需要麦克风权限才能使用语音唤醒")
                }
            }
        }
    }

    // 唤醒词连续监听：开关 / 识别服务 / Key / 唤醒词变化时启动或停止
    LaunchedEffect(wakeEnabled, asrProvider, asrApiKey, wakeWord) {
        if (wakeEnabled) {
            voiceController.startWakeMode(asrApiKey, wakeWord, asrProvider)
        } else {
            voiceController.stopWakeMode()
        }
    }

    // 任务执行期间保持监听，仅匹配“停止/取消”等打断词
    LaunchedEffect(wakeEnabled, isRunning) {
        voiceController.setInterruptMode(wakeEnabled && isRunning)
    }

    // 语音播报：开启时预热本地 TTS
    LaunchedEffect(ttsEnabled) {
        if (ttsEnabled) SpeechOutput.warmUp(context) else SpeechOutput.stop()
    }

    // 单独唤醒时播报提示
    LaunchedEffect(voiceState.state, wakeEnabled, ttsEnabled) {
        if (wakeEnabled && ttsEnabled && voiceState.state == VoiceState.WAKE_FOLLOW_UP) {
            SpeechOutput.speak(context, "我在，请说指令")
        }
    }

    // 唤醒模式识别出指令后直接执行；执行中识别到停止词则打断任务
    val latestOnExecute by rememberUpdatedState(onExecute)
    val latestOnStop by rememberUpdatedState(onStop)
    val currentShizukuAvailable by rememberUpdatedState(shizukuAvailable)
    val currentOnShizukuRequired by rememberUpdatedState(onShizukuRequired)
    val currentTtsEnabled by rememberUpdatedState(ttsEnabled)
    DisposableEffect(Unit) {
        voiceController.onCommand = { command ->
            voiceDraft.reset()
            inputText = command
            if (currentShizukuAvailable && command.isNotBlank()) {
                if (currentTtsEnabled) {
                    SpeechOutput.speak(context, "好的，准备$command")
                }
                keyboardController?.hide()
                focusManager.clearFocus()
                latestOnExecute(command)
            } else if (!currentShizukuAvailable) {
                currentOnShizukuRequired()
            }
        }
        voiceController.onInterrupt = {
            if (currentTtsEnabled) {
                SpeechOutput.speak(context, "好的，已停止")
            }
            latestOnStop()
        }
        onDispose {
            voiceController.release()
            SpeechOutput.release()
        }
    }

    fun startVoice() {
        if (asrProvider == ASR_PROVIDER_VOLC && asrApiKey.isBlank()) {
            voiceController.setError("请先在设置中配置语音识别 API Key")
            return
        }
        if (!shizukuAvailable) {
            onShizukuRequired()
            return
        }
        keyboardController?.hide()
        focusManager.clearFocus()
        voiceDraft.begin(inputText)
        if (voiceController.hasMicPermission()) {
            voiceController.start(asrApiKey, asrProvider)
        } else {
            pendingVoiceAction = "single"
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    fun stopVoiceAndExecute() {
        coroutineScope.launch {
            val result = voiceController.finish()
            result.onSuccess { transcript ->
                val text = voiceDraft.update(transcript, inputText).trim()
                voiceDraft.reset()
                inputText = text
                if (text.isNotEmpty()) {
                    if (ttsEnabled) {
                        SpeechOutput.speak(context, "好的，准备$text")
                    }
                    keyboardController?.hide()
                    focusManager.clearFocus()
                    onExecute(text)
                }
            }
        }
    }

    fun handleToggleTts() {
        val next = !ttsEnabled
        onUpdateTtsEnabled(next)
        if (next) {
            SpeechOutput.warmUp(context)
            SpeechOutput.speak(context, "语音播报已开启")
        } else {
            SpeechOutput.stop()
        }
    }

    fun handleToggleWake() {
        if (wakeEnabled) {
            onUpdateWakeEnabled(false)
            return
        }
        if (!voiceController.hasMicPermission()) {
            pendingVoiceAction = "wake"
            permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        } else {
            onUpdateWakeEnabled(true)
        }
    }

    // 单次录音的中间识别结果回填输入框（不覆盖手动编辑）
    LaunchedEffect(voiceState.partialText, isRunning, wakeEnabled) {
        if (!isRunning && !wakeEnabled && voiceState.partialText.isNotEmpty()) {
            inputText = voiceDraft.update(voiceState.partialText, inputText)
        }
    }

    // 记录上一次的运行状态，用于检测任务结束
    var wasRunning by remember { mutableStateOf(false) }

    // 任务结束时清空输入框
    LaunchedEffect(isRunning) {
        if (wasRunning && !isRunning) {
            // 从运行中变为未运行，说明任务结束
            inputText = ""
        }
        wasRunning = isRunning
    }

    // 自动滚动到底部
    LaunchedEffect(logs.size) {
        if (logs.isNotEmpty()) {
            listState.animateScrollToItem(logs.size - 1)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.background)
            .imePadding()
    ) {
        // 顶部标题
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "肉包",
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.primary
                    )
                    Text(
                        text = if (shizukuAvailable) "准备就绪，告诉我你想做什么" else "请先连接 Shizuku",
                        fontSize = 14.sp,
                        color = if (shizukuAvailable) colors.textSecondary else colors.error
                    )
                }

                Spacer(modifier = Modifier.width(8.dp))

                // 右上角：语音唤醒（聆听）与语音播报（嘴巴说话）开关
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    IconButton(
                        onClick = { handleToggleWake() },
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(
                                if (wakeEnabled) colors.primary.copy(alpha = 0.15f)
                                else colors.backgroundInput
                            )
                    ) {
                        Icon(
                            imageVector = Icons.Default.Hearing,
                            contentDescription = if (wakeEnabled) "关闭语音唤醒" else "开启语音唤醒",
                            tint = if (wakeEnabled) colors.primary else colors.textSecondary,
                            modifier = Modifier.size(22.dp)
                        )
                    }

                    IconButton(
                        onClick = { handleToggleTts() },
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(
                                if (ttsEnabled) colors.primary.copy(alpha = 0.15f)
                                else colors.backgroundInput
                            )
                            .semantics {
                                contentDescription = if (ttsEnabled) "关闭语音播报" else "开启语音播报"
                            }
                    ) {
                        SpeakingMouthIcon(
                            tint = if (ttsEnabled) colors.primary else colors.textSecondary,
                            modifier = Modifier.size(22.dp)
                        )
                    }

                    if (!shizukuAvailable) {
                        IconButton(
                            onClick = onRefreshShizuku,
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(colors.backgroundCard)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "刷新 Shizuku 状态",
                                tint = colors.primary,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
            }
        }

        // 内容区域
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            if (isRunning || logs.isNotEmpty()) {
                // 执行中或有日志时显示日志
                ExecutionLogView(
                    logs = logs,
                    isRunning = isRunning,
                    currentStep = agentState?.currentStep ?: 0,
                    currentModel = currentModel,
                    listState = listState,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                // 空闲时显示预设命令
                PresetCommandsView(
                    onCommandClick = { command ->
                        if (shizukuAvailable) {
                            inputText = command
                        } else {
                            onShizukuRequired()
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        // 底部输入区域
        InputArea(
            inputText = inputText,
            onInputChange = { inputText = it },
            onExecute = {
                val voiceBusy = voiceState.state == VoiceState.STARTING ||
                    voiceState.state == VoiceState.RECORDING ||
                    voiceState.state == VoiceState.TRANSCRIBING
                if (inputText.isNotBlank() && !voiceBusy) {
                    // 收起键盘并清除焦点
                    keyboardController?.hide()
                    focusManager.clearFocus()
                    onExecute(inputText)
                }
            },
            onStop = {
                // 停止任务并清空输入框
                inputText = ""
                onStop()
            },
            isRunning = isRunning,
            enabled = shizukuAvailable,
            onInputClick = {
                if (!shizukuAvailable) {
                    onShizukuRequired()
                }
            },
            voiceState = voiceState.state,
            voiceError = voiceState.error,
            voicePartialText = voiceState.partialText,
            voiceLoading = voiceState.loadingModel,
            wakeEnabled = wakeEnabled,
            wakeWord = wakeWord,
            onMicClick = {
                when (voiceState.state) {
                    VoiceState.IDLE -> startVoice()
                    VoiceState.STARTING -> voiceController.cancel()
                    VoiceState.RECORDING -> stopVoiceAndExecute()
                    VoiceState.TRANSCRIBING,
                    VoiceState.WAKE_LISTENING,
                    VoiceState.WAKE_FOLLOW_UP -> Unit
                }
            }
        )
    }
}

@Composable
fun PresetCommandsView(
    onCommandClick: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = BaoziTheme.colors
    Column(
        modifier = modifier.padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = "试试这些指令",
            fontSize = 16.sp,
            fontWeight = FontWeight.Medium,
            color = colors.textSecondary,
            modifier = Modifier.padding(bottom = 16.dp)
        )

        presetCommands.chunked(2).forEach { rowCommands ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                rowCommands.forEach { preset ->
                    PresetCommandCard(
                        preset = preset,
                        onClick = { onCommandClick(preset.command) },
                        modifier = Modifier.weight(1f)
                    )
                }
                // 如果是奇数，补一个空白
                if (rowCommands.size == 1) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
fun PresetCommandCard(
    preset: PresetCommand,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = BaoziTheme.colors
    Card(
        modifier = modifier
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = colors.backgroundCard
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = preset.icon,
                fontSize = 24.sp
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text(
                    text = preset.title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                    color = colors.textPrimary
                )
                Text(
                    text = preset.command,
                    fontSize = 11.sp,
                    color = colors.textSecondary,
                    maxLines = 1
                )
            }
        }
    }
}

@Composable
fun ExecutionLogView(
    logs: List<String>,
    isRunning: Boolean,
    currentStep: Int,
    currentModel: String,
    listState: androidx.compose.foundation.lazy.LazyListState,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        // 执行状态指示器
        if (isRunning) {
            ExecutingIndicator(currentStep = currentStep, currentModel = currentModel)
        }

        // 日志列表
        LazyColumn(
            state = listState,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            items(logs) { log ->
                LogItem(log = log)
            }
        }
    }
}

@Composable
fun ExecutingIndicator(currentStep: Int, currentModel: String = "") {
    val colors = BaoziTheme.colors
    val infiniteTransition = rememberInfiniteTransition(label = "executing")
    val animatedProgress by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1500, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "progress"
    )

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Card(
            shape = RoundedCornerShape(12.dp),
            colors = CardDefaults.cardColors(containerColor = colors.backgroundCard)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // 动画圆点
                        Box(
                            modifier = Modifier
                                .size(12.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.sweepGradient(
                                        listOf(Primary, Secondary, Primary)
                                    )
                                )
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "正在执行 Step $currentStep",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.primary
                        )
                    }
                    // 显示当前模型
                    if (currentModel.isNotEmpty()) {
                        Text(
                            text = currentModel,
                            fontSize = 11.sp,
                            color = colors.textHint,
                            maxLines = 1
                        )
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                // 进度条
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(colors.backgroundInput)
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(animatedProgress)
                            .fillMaxHeight()
                            .background(
                                Brush.horizontalGradient(
                                    listOf(Primary, Secondary)
                                )
                            )
                    )
                }
            }
        }
    }
}

@Composable
fun LogItem(log: String) {
    val colors = BaoziTheme.colors
    val logColor = when {
        log.contains("❌") -> colors.error
        log.contains("✅") -> colors.success
        log.contains("📋") || log.contains("🎬") -> colors.secondary
        log.contains("Step") || log.contains("=====") -> colors.primary
        log.contains("⛔") -> colors.error
        else -> colors.textSecondary
    }

    Text(
        text = log,
        fontSize = 12.sp,
        color = logColor,
        modifier = Modifier.padding(vertical = 2.dp)
    )
}

@Composable
fun InputArea(
    inputText: String,
    onInputChange: (String) -> Unit,
    onExecute: () -> Unit,
    onStop: () -> Unit,
    isRunning: Boolean,
    enabled: Boolean,
    onInputClick: () -> Unit = {},
    voiceState: VoiceState = VoiceState.IDLE,
    voiceError: String? = null,
    voicePartialText: String = "",
    voiceLoading: Boolean = false,
    wakeEnabled: Boolean = false,
    wakeWord: String = DEFAULT_WAKE_WORD,
    onMicClick: () -> Unit = {}
) {
    val colors = BaoziTheme.colors
    val singleVoiceBusy = voiceState == VoiceState.STARTING ||
        voiceState == VoiceState.RECORDING ||
        voiceState == VoiceState.TRANSCRIBING

    val statusText = when {
        isRunning && wakeEnabled -> "执行中，说“停止”可语音打断"
        !isRunning && voiceError != null -> voiceError
        !isRunning && voiceLoading -> "正在加载本地语音模型…"
        !isRunning && wakeEnabled && voiceState == VoiceState.WAKE_FOLLOW_UP -> "已唤醒，请说指令"
        !isRunning && wakeEnabled && voiceState == VoiceState.WAKE_LISTENING ->
            if (voicePartialText.isNotEmpty()) "正在识别：$voicePartialText"
            else "正在等待唤醒词…（说“$wakeWord”开始）"
        !isRunning && voiceState == VoiceState.STARTING -> "正在启动语音识别…"
        !isRunning && voiceState == VoiceState.RECORDING ->
            if (voicePartialText.isNotEmpty()) "正在识别，点击麦克风结束并执行：$voicePartialText"
            else "正在识别，点击麦克风结束并执行"
        !isRunning && voiceState == VoiceState.TRANSCRIBING -> "正在整理识别结果…"
        else -> null
    }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = colors.backgroundCard,
        shadowElevation = 8.dp
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            if (statusText != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 24.dp, end = 24.dp, top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (voiceLoading || voiceState == VoiceState.STARTING || voiceState == VoiceState.TRANSCRIBING) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 2.dp,
                            color = colors.primary
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                    }
                    Text(
                        text = statusText,
                        fontSize = 12.sp,
                        color = if (voiceError != null && (voiceState == VoiceState.IDLE || wakeEnabled)) {
                            colors.error
                        } else {
                            colors.textSecondary
                        },
                        maxLines = 2
                    )
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = if (isRunning) Arrangement.Center else Arrangement.Start
            ) {
                if (isRunning) {
                    // 运行中只显示停止按钮
                    Button(
                        onClick = onStop,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.error
                        ),
                        shape = RoundedCornerShape(24.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "停止",
                            tint = Color.White,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "停止执行",
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                } else {
                    // 输入框
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(24.dp))
                            .background(colors.backgroundInput)
                            .then(
                                if (!enabled) {
                                    Modifier.clickable { onInputClick() }
                                } else {
                                    Modifier
                                }
                            )
                            .padding(horizontal = 16.dp, vertical = 14.dp)
                    ) {
                        if (enabled) {
                            // Shizuku 已连接，显示可编辑的输入框
                            BasicTextField(
                                value = inputText,
                                onValueChange = onInputChange,
                                textStyle = TextStyle(
                                    color = colors.textPrimary,
                                    fontSize = 15.sp
                                ),
                                cursorBrush = SolidColor(colors.primary),
                                modifier = Modifier.fillMaxWidth(),
                                decorationBox = { innerTextField ->
                                    Box {
                                        if (inputText.isEmpty()) {
                                            Text(
                                                text = if (wakeEnabled) "说“$wakeWord”唤醒" else "告诉肉包你想做什么...",
                                                color = colors.textHint,
                                                fontSize = 15.sp
                                            )
                                        }
                                        innerTextField()
                                    }
                                }
                            )
                        } else {
                            // Shizuku 未连接，显示提示文字
                            Text(
                                text = "请先连接 Shizuku",
                                color = colors.textHint,
                                fontSize = 15.sp
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    // 麦克风按钮（单次录音；唤醒模式开启时禁用）
                    IconButton(
                        onClick = onMicClick,
                        enabled = enabled && !wakeEnabled && voiceState != VoiceState.TRANSCRIBING,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(
                                if (voiceState == VoiceState.RECORDING) colors.primary
                                else colors.backgroundInput
                            )
                    ) {
                        when (voiceState) {
                            VoiceState.STARTING,
                            VoiceState.TRANSCRIBING -> CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = colors.primary
                            )
                            VoiceState.RECORDING -> Icon(
                                imageVector = Icons.Default.Stop,
                                contentDescription = "结束语音并执行",
                                tint = Color.White,
                                modifier = Modifier.size(22.dp)
                            )
                            else -> Icon(
                                imageVector = Icons.Default.Mic,
                                contentDescription = "语音输入",
                                tint = if (enabled && !wakeEnabled) colors.primary else colors.textHint,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.width(8.dp))

                    // 发送按钮
                    IconButton(
                        onClick = onExecute,
                        enabled = enabled && inputText.isNotBlank() && !singleVoiceBusy,
                        modifier = Modifier
                            .size(48.dp)
                            .clip(CircleShape)
                            .background(
                                if (inputText.isNotBlank() && enabled && !singleVoiceBusy) colors.primary
                                else colors.backgroundInput
                            )
                    ) {
                        Icon(
                            imageVector = Icons.Default.Send,
                            contentDescription = "发送",
                            tint = Color.White,
                            modifier = Modifier.size(24.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * 语音播报图标：人的侧脸剪影（保留嘴巴所在的前半张脸、右侧约 70%），带眼睛、张开的嘴和声波。
 */
@Composable
fun SpeakingMouthIcon(
    tint: Color,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val strokeWidth = w * 0.075f

        // 侧脸剪影：额头 → 短鼻 → 唇 → 下巴，左侧裁掉约 30%
        val face = Path().apply {
            moveTo(w * 0.30f, h * 0.18f)
            cubicTo(w * 0.38f, h * 0.09f, w * 0.58f, h * 0.10f, w * 0.65f, h * 0.24f)
            cubicTo(w * 0.67f, h * 0.29f, w * 0.67f, h * 0.34f, w * 0.71f, h * 0.39f)
            cubicTo(w * 0.74f, h * 0.42f, w * 0.72f, h * 0.45f, w * 0.66f, h * 0.46f)
            cubicTo(w * 0.70f, h * 0.48f, w * 0.70f, h * 0.51f, w * 0.66f, h * 0.52f)
            cubicTo(w * 0.71f, h * 0.54f, w * 0.70f, h * 0.58f, w * 0.65f, h * 0.59f)
            cubicTo(w * 0.64f, h * 0.67f, w * 0.63f, h * 0.75f, w * 0.57f, h * 0.80f)
            cubicTo(w * 0.51f, h * 0.85f, w * 0.39f, h * 0.86f, w * 0.30f, h * 0.86f)
            close()
        }
        // 眼睛与张开的嘴巴（EvenOdd 镂空，露出按钮背景色）
        val cutouts = Path().apply {
            addOval(Rect(w * 0.435f, h * 0.30f, w * 0.515f, h * 0.38f))
            addOval(Rect(w * 0.49f, h * 0.52f, w * 0.68f, h * 0.62f))
        }
        val icon = Path().apply {
            fillType = PathFillType.EvenOdd
            addPath(face)
            addPath(cutouts)
        }
        drawPath(path = icon, color = tint)

        // 嘴前的声音弧线
        drawArc(
            color = tint,
            startAngle = -55f,
            sweepAngle = 110f,
            useCenter = false,
            topLeft = Offset(w * 0.80f, h * 0.45f),
            size = Size(w * 0.10f, h * 0.24f),
            style = Stroke(width = strokeWidth * 0.85f, cap = StrokeCap.Round)
        )
        drawArc(
            color = tint,
            startAngle = -55f,
            sweepAngle = 110f,
            useCenter = false,
            topLeft = Offset(w * 0.80f, h * 0.35f),
            size = Size(w * 0.18f, h * 0.44f),
            style = Stroke(width = strokeWidth * 0.8f, cap = StrokeCap.Round)
        )
    }
}
