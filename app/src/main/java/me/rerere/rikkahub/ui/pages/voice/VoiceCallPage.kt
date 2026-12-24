package me.rerere.rikkahub.ui.pages.voice

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowUp02
import me.rerere.hugeicons.stroke.CallEnd01
import me.rerere.hugeicons.stroke.Mic01
import me.rerere.hugeicons.stroke.MicOff01
import me.rerere.hugeicons.stroke.Camera01
import me.rerere.hugeicons.stroke.VolumeHigh
import coil3.compose.AsyncImage
import me.rerere.rikkahub.data.model.Avatar
import me.rerere.rikkahub.service.VoiceCallService
import me.rerere.rikkahub.ui.components.ui.permission.PermissionCamera
import me.rerere.rikkahub.ui.components.ui.permission.PermissionPostNotifications
import me.rerere.rikkahub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkahub.ui.components.ui.permission.PermissionRecordAudio
import me.rerere.rikkahub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkahub.voice.cleanCallDisplayText
import kotlin.uuid.Uuid

// 等待接听页：深色雪夜底；通话中：纯黑底（参考图）
private val ColorBgTop = Color(0xFF2E2E34)
private val ColorBgBottom = Color(0xFF101014)
private val ColorTextPrimary = Color.White
private val ColorTextSecondary = Color.White.copy(alpha = 0.7f)
private val ColorTextDim = Color.White.copy(alpha = 0.45f)
private val ColorMonologue = Color(0xFFB0BEC5)
private val ColorHangUp = Color(0xFFE5484D)

@Composable
fun VoiceCallPage(
    conversationId: Uuid,
    // 聊天页「+」入口：打开就开摄像头 / 走 PaiVoice 服务；顶栏与来电保持原路径
    startWithVideo: Boolean = false,
    usePaiVoice: Boolean = false,
    // AI 主动打来、已接听：直接接通，不响铃问 AI
    preAccepted: Boolean = false,
    // AI 来电时他自己写的那句话，接通后由他先开口
    incomingReason: String = "",
    // 她上传的助手头像与名字（为空显示 Eli）
    assistantName: String = "",
    assistantAvatar: Avatar? = null,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    var boundService by remember { mutableStateOf<VoiceCallService?>(null) }
    val asrPermission = rememberPermissionState(PermissionRecordAudio)
    val cameraPermission = rememberPermissionState(PermissionCamera)
    val notificationPermission = rememberPermissionState(PermissionPostNotifications)
    val activeConversationId by VoiceCallService.activeConversationId
        .collectAsStateWithLifecycle()
    // 已有别的窗口在通话：本页不能绑上他的通话界面、更不能挂断别人的通话
    val otherCallActive = activeConversationId != null &&
        activeConversationId != conversationId.toString()
    // 点了打开相机/取消静音但权限还没拿到：授权回来自动补上动作，不用再点一次
    var pendingVideoOn by remember(conversationId) { mutableStateOf(false) }
    var pendingUnmute by remember(conversationId) { mutableStateOf(false) }
    val dialogueListState = rememberLazyListState()

    fun startServiceIntent() = Intent(context, VoiceCallService::class.java).apply {
        putExtra("conversationId", conversationId.toString())
        putExtra("video", startWithVideo)
        putExtra("paiVoice", usePaiVoice)
        putExtra("preAccepted", preAccepted)
        putExtra("incomingReason", incomingReason)
    }
    
    val connection = remember {
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
                boundService = (binder as? VoiceCallService.VoiceCallBinder)?.getService()
            }
            override fun onServiceDisconnected(name: ComponentName?) { 
                boundService = null 
            }
        }
    }
    
    // 通话悬浮球：通话界面在前台时藏球，切去别的 app/页面就露出来
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> VoiceCallService.setCallPageVisible(true)
                Lifecycle.Event.ON_PAUSE -> VoiceCallService.setCallPageVisible(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            VoiceCallService.setCallPageVisible(false)
        }
    }

    DisposableEffect(conversationId) {
        if (VoiceCallService.activeConversationId.value == null &&
            asrPermission.allRequiredPermissionsGranted
        ) {
            context.startService(startServiceIntent())
        }
        val intent = Intent(context, VoiceCallService::class.java)
        context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        onDispose { 
            try { 
                context.unbindService(connection) 
            } catch (_: Exception) {} 
        }
    }
    
    LaunchedEffect(asrPermission.allRequiredPermissionsGranted) {
        if (asrPermission.allRequiredPermissionsGranted &&
            VoiceCallService.activeConversationId.value == null) {
            context.startService(startServiceIntent())
        }
        // 视频通话：麦克风拿到后再补要摄像头权限（两个弹窗不能同时弹）
        if (asrPermission.allRequiredPermissionsGranted && startWithVideo &&
            !cameraPermission.allRequiredPermissionsGranted
        ) {
            cameraPermission.requestPermissions()
        }
        // 通知权限：Eli 主动来电时后台全屏通知要用，麦克风之后再补要
        if (asrPermission.allRequiredPermissionsGranted &&
            android.os.Build.VERSION.SDK_INT >= 33 &&
            !notificationPermission.allRequiredPermissionsGranted
        ) {
            notificationPermission.requestPermissions()
        }
    }
    
    LaunchedEffect(Unit) {
        // 摄像头权限由上面麦克风授权后的 effect 补要，避免两个弹窗同时弹
        if (!asrPermission.allRequiredPermissionsGranted && !otherCallActive) {
            asrPermission.requestPermissions()
        }
    }

    LaunchedEffect(cameraPermission.allRequiredPermissionsGranted, boundService) {
        val service = boundService
        if (pendingVideoOn && cameraPermission.allRequiredPermissionsGranted && service != null) {
            pendingVideoOn = false
            if (!service.uiState.value.isVideoOn) {
                service.toggleVideoMode()
            }
        }
    }

    LaunchedEffect(asrPermission.allRequiredPermissionsGranted, boundService) {
        val service = boundService
        if (pendingUnmute && asrPermission.allRequiredPermissionsGranted && service != null) {
            pendingUnmute = false
            if (service.uiState.value.isMuted) {
                service.toggleMute()
            }
        }
    }
    
    val idleUiState = remember { MutableStateFlow(VoiceCallUiState()).asStateFlow() }
    val uiState by (boundService?.uiState ?: idleUiState)
        .collectAsStateWithLifecycle(initialValue = VoiceCallUiState())

    // 他用 end_voice_call 主动挂断：自动退回聊天（不然页面停在通话界面，
    // 看起来像没挂掉）。只认进入本页之后发生的事件，防旧事件误退。
    val aiHangUpEvent by VoiceCallService.aiHangUpEvent.collectAsStateWithLifecycle()
    val pageEnteredAt = remember { System.currentTimeMillis() }
    LaunchedEffect(aiHangUpEvent) {
        if (aiHangUpEvent > pageEnteredAt) {
            delay(800)
            onBack()
        }
    }
    // 他拒接她打来的电话：先让她看清「对方已拒绝：留言」，再自动退回聊天
    LaunchedEffect(uiState.status, uiState.errorMessage) {
        if (uiState.status == VoiceCallStatus.Error &&
            uiState.errorMessage?.startsWith("对方已拒绝") == true
        ) {
            delay(3000)
            onBack()
        }
    }
    
    // 通话中打字：输入框常驻底部，发送后他仍走通话文本+TTS 回复
    var typedText by remember { mutableStateOf("") }
    fun sendTyped() {
        val text = typedText.trim()
        if (text.isEmpty()) return
        // 发送成功才清空；未接通/断开时保留内容不丢字
        if (boundService?.sendTypedText(text) == true) {
            typedText = ""
        }
    }

    // 挂断/取消：还没绑上服务时也不能只退页面把通话留后台，停掉服务兜底
    // （服务 onDestroy 会走 endCall 清理）
    fun hangUpAndBack() {
        if (boundService != null) {
            boundService?.endCall()
        } else if (!otherCallActive) {
            context.stopService(Intent(context, VoiceCallService::class.java))
        }
        onBack()
    }

    // 服务只有三态循环 toggleVideoMode（关→实时→陪伴→关），
    // 界面上的「关闭相机」「实时/陪伴」要按当前态补足次数才能落到目标态
    fun closeCamera() {
        when (uiState.videoMode) {
            VideoMode.Live -> {
                boundService?.toggleVideoMode()
                boundService?.toggleVideoMode()
            }
            VideoMode.Companion -> boundService?.toggleVideoMode()
            VideoMode.Off -> Unit
        }
    }

    fun switchCompanionLive() {
        when (uiState.videoMode) {
            VideoMode.Live -> boundService?.toggleVideoMode()
            VideoMode.Companion -> {
                boundService?.toggleVideoMode()
                boundService?.toggleVideoMode()
            }
            VideoMode.Off -> Unit
        }
    }

    // 权限说明/永久拒绝对话框（不渲染的话被拒后会静默卡住）
    PermissionManager(permissionState = asrPermission)
    PermissionManager(permissionState = cameraPermission)

    BackHandler { onBack() }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .then(
                if (uiState.status == VoiceCallStatus.Calling) {
                    Modifier.background(Brush.verticalGradient(listOf(ColorBgTop, ColorBgBottom)))
                } else {
                    Modifier.background(Color.Black)
                }
            )
    ) {
        if (otherCallActive) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    "当前有通话进行中",
                    color = ColorTextPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "请先挂断正在进行的通话，再打这个窗口。",
                    color = ColorTextSecondary,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(24.dp))
                TextButton(onClick = onBack) {
                    Text("返回", color = ColorTextSecondary)
                }
            }
            return@Box
        }

        // 没麦克风权限：通话起不来，明说并给授权入口（永久拒绝走系统设置）
        if (!asrPermission.allRequiredPermissionsGranted &&
            activeConversationId == null
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                CallAvatar(
                    name = assistantName.ifBlank { "Eli" },
                    avatar = assistantAvatar,
                    size = 120.dp,
                    circular = true
                )
                Spacer(Modifier.height(20.dp))
                Text(
                    "需要麦克风权限才能通话",
                    color = ColorTextPrimary,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(Modifier.height(8.dp))
                Text(
                    "授权后他才能听见你说话；不授权也可以先返回打字聊天。",
                    color = ColorTextSecondary,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(24.dp))
                val permanentlyDenied =
                    asrPermission.permanentlyDeniedPermissions.isNotEmpty()
                Button(
                    onClick = {
                        if (permanentlyDenied) asrPermission.openAppSettings()
                        else asrPermission.requestPermissions()
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color.White,
                        contentColor = Color.Black
                    ),
                    shape = RoundedCornerShape(24.dp)
                ) {
                    Text(if (permanentlyDenied) "去系统设置开启" else "授权麦克风")
                }
                Spacer(Modifier.height(12.dp))
                TextButton(onClick = onBack) {
                    Text("返回", color = ColorTextSecondary)
                }
            }
            return@Box
        }

        // Calling状态：呼叫等待页面
        if (uiState.status == VoiceCallStatus.Calling) {
            CallingWaitScreen(
                assistantName = assistantName,
                assistantAvatar = assistantAvatar,
                ringingStartedAtMs = uiState.ringingStartedAtMs,
                onCancel = { hangUpAndBack() }
            )
            return@Box
        }

        Column(
            // imePadding 加在外层：键盘弹起整列上移，打字框贴键盘、
            // 底部按钮不被键盘盖住悬空
            modifier = Modifier.fillMaxSize().imePadding(),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // 顶部（通话中参考图）：名字 / 状态（在想…·听你说）/ 计时，接通起实时增加
            val totalSeconds = uiState.callDurationSeconds
            val durationText = if (totalSeconds >= 3600) {
                String.format("%d:%02d:%02d", totalSeconds / 3600, (totalSeconds % 3600) / 60, totalSeconds % 60)
            } else {
                String.format("%02d:%02d", totalSeconds / 60, totalSeconds % 60)
            }
            Spacer(Modifier.height(48.dp))
            Text(
                assistantName.ifBlank { "Eli" },
                color = ColorTextPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(2.dp))
            Text(
                statusText(uiState.status),
                color = ColorTextSecondary,
                fontSize = 13.sp
            )
            Text(
                durationText,
                color = ColorTextSecondary,
                fontSize = 13.sp
            )
            Spacer(Modifier.height(24.dp))

            // 视频模式：摄像头预览；语音模式：助手头像圆形居中（通话中参考图）
            if (uiState.isVideoOn) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(240.dp)
                        .padding(horizontal = 16.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(Color(0xFF1C1C1E)),
                    contentAlignment = Alignment.Center
                ) {
                    if (cameraPermission.allRequiredPermissionsGranted) {
                        CameraPreview(
                            isFrontCamera = uiState.isFrontCamera,
                            modifier = Modifier.fillMaxSize(),
                            // 预览同会话抽帧给服务，他看到的就是这个画面
                            onFrame = { jpeg -> boundService?.onPreviewFrame(jpeg) }
                        )
                        // 前后摄像头翻转
                        Surface(
                            onClick = { boundService?.switchCamera() },
                            shape = CircleShape,
                            color = Color.Black.copy(alpha = 0.45f),
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(10.dp)
                        ) {
                            Text(
                                "翻转",
                                color = Color.White,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                "摄像头未授权，他看不到画面",
                                color = ColorTextSecondary,
                                fontSize = 13.sp
                            )
                            Spacer(Modifier.height(8.dp))
                            TextButton(onClick = { cameraPermission.requestPermissions() }) {
                                Text("授权摄像头", color = ColorTextPrimary)
                            }
                        }
                    }
                }
                Text(
                    text = when {
                        // 本地路径没配视觉模型：只有预览，他看不到，别让她以为他能看
                        !uiState.visionConfigured ->
                            "未配置视觉模型，他看不到画面（设置里配视觉模型）"
                        uiState.videoMode == VideoMode.Companion -> "陪伴模式 · 他能看到画面"
                        else -> "视频通话 · 他能看到画面"
                    },
                    color = ColorTextSecondary,
                    fontSize = 12.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )
                if (uiState.lastFrameDescription.isNotBlank()) {
                    Text(
                        text = "他看到：" + uiState.lastFrameDescription,
                        color = ColorTextDim,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 2.dp, start = 16.dp, end = 16.dp)
                    )
                }
            } else {
                CallAvatar(
                    name = assistantName.ifBlank { "Eli" },
                    avatar = assistantAvatar,
                    size = 160.dp,
                    circular = true
                )
            }

            Spacer(Modifier.height(12.dp))

            if (boundService == null) {
                Spacer(Modifier.height(8.dp))
                CircularProgressIndicator(
                    color = Color.White.copy(alpha = 0.5f), 
                    strokeWidth = 2.dp, 
                    modifier = Modifier.size(18.dp)
                )
            }

            Spacer(Modifier.height(8.dp))

            // 他的 thinking/markdown/代码过滤后为空时整行不占位，只显示正文
            val visibleDialogue = remember(uiState.dialogue) {
                uiState.dialogue.filter { dialogueDisplayText(it).isNotBlank() }
            }
            val assistantDisplayText = remember(uiState.assistantText) {
                dialogueDisplayText(DialogueLine("assistant", uiState.assistantText))
            }

            // 对话列表：只有本来就在底部附近时才自动滚到底，
            // 她翻上去看旧字幕时新一句不把她拽回去
            // （旧写法用 isScrollInProgress 标记，自动滚动本身也会触发它）
            LaunchedEffect(visibleDialogue.size, assistantDisplayText) {
                val info = dialogueListState.layoutInfo
                if (info.totalItemsCount > 0) {
                    val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: 0
                    if (lastVisible >= info.totalItemsCount - 2) {
                        // 滚到真正的最后一项（含流式中的那句），不是上一句
                        dialogueListState.animateScrollToItem(info.totalItemsCount - 1)
                    }
                }
            }

            LazyColumn(
                state = dialogueListState,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                contentPadding = PaddingValues(vertical = 8.dp)
            ) {
                items(visibleDialogue) { line ->
                    DialogueBubble(line)
                }
                
                if (uiState.userTranscript.isNotBlank() && 
                    uiState.status == VoiceCallStatus.Listening) {
                    item { 
                        DialogueBubble(
                            DialogueLine("user", uiState.userTranscript + " ...")
                        ) 
                    }
                }
                
                if (assistantDisplayText.isNotBlank() &&
                    (uiState.status == VoiceCallStatus.Processing ||
                     uiState.status == VoiceCallStatus.Speaking)
                ) {
                    item {
                        val mono = uiState.assistantText.trim()
                            .replace(Regex("^\\[[A-Za-z][A-Za-z ]*\\]\\s*"), "")
                            .let {
                                it.startsWith("[独白]") || it.startsWith("【独白】")
                            }
                        DialogueBubble(
                            DialogueLine("assistant", uiState.assistantText, isMonologue = mono)
                        )
                    }
                }
            }

            if (uiState.queuedMessages > 0) {
                Text(
                    "${uiState.queuedMessages} 条消息排队中", 
                    color = ColorTextDim, 
                    fontSize = 11.sp, 
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }

            uiState.errorMessage?.let {
                Text(
                    it, 
                    color = Color(0xFFEF9A9A), 
                    fontSize = 12.sp, 
                    textAlign = TextAlign.Center, 
                    modifier = Modifier.padding(horizontal = 32.dp, vertical = 4.dp)
                )
            }

            // 打字输入框常驻（参考图「打字说点什么」），键盘顶起不遮挡
            run {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                ) {
                    OutlinedTextField(
                        value = typedText,
                        onValueChange = { typedText = it },
                        placeholder = {
                            Text("打字说点什么", color = ColorTextDim, fontSize = 14.sp)
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(24.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedTextColor = ColorTextPrimary,
                            unfocusedTextColor = ColorTextPrimary,
                            focusedContainerColor = Color(0xFF2C2C2E),
                            unfocusedContainerColor = Color(0xFF2C2C2E),
                            focusedBorderColor = Color.Transparent,
                            unfocusedBorderColor = Color.Transparent,
                            cursorColor = Color.White,
                        ),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { sendTyped() }),
                        maxLines = 3,
                    )
                    val canSend = typedText.isNotBlank() && boundService != null &&
                        uiState.isConnected
                    Surface(
                        onClick = { sendTyped() },
                        shape = CircleShape,
                        color = if (canSend) Color(0xFF48484A)
                        else Color(0xFF2C2C2E),
                        modifier = Modifier.size(44.dp),
                        enabled = canSend
                    ) {
                        Box(
                            modifier = Modifier.fillMaxSize(),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                HugeIcons.ArrowUp02,
                                "发送",
                                tint = if (canSend) Color.White
                                else Color.White.copy(alpha = 0.4f),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }

            // 视频时保留陪伴/实时切换小钮，不占底部三钮
            if (uiState.isVideoOn) {
                SmallCallPill(
                    icon = HugeIcons.Camera01,
                    label = if (uiState.videoMode == VideoMode.Companion) "实时" else "陪伴",
                    active = uiState.videoMode == VideoMode.Companion,
                    enabled = true,
                    onClick = { switchCompanionLive() }
                )
                Spacer(Modifier.height(10.dp))
            }

            // 底部按钮（通话中参考图 + 免提）：打开相机 / 说话·静音 / 免提 / 红挂断
            Row(
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .padding(bottom = 36.dp)
            ) {
                CallBtn(
                    HugeIcons.Camera01,
                    if (uiState.isVideoOn) "关闭相机" else "打开相机",
                    {
                        when {
                            uiState.isVideoOn -> closeCamera()
                            !cameraPermission.allRequiredPermissionsGranted -> {
                                // 先授权，回来自动打开；不能没权限就把视频态打开
                                pendingVideoOn = true
                                cameraPermission.requestPermissions()
                            }
                            else -> boundService?.toggleVideoMode()
                        }
                    },
                    if (uiState.isVideoOn) Color.White else Color(0xFF2C2C2E),
                    if (uiState.isVideoOn) Color.Black else Color.White,
                    boundService != null,
                    64.dp
                )
                CallBtn(
                    if (uiState.isMuted) HugeIcons.MicOff01 else HugeIcons.Mic01,
                    if (uiState.isMuted) "说话" else "静音",
                    {
                        if (uiState.isMuted &&
                            !asrPermission.allRequiredPermissionsGranted
                        ) {
                            pendingUnmute = true
                            asrPermission.requestPermissions()
                        } else {
                            boundService?.toggleMute()
                        }
                    },
                    if (uiState.isMuted) Color.White else Color(0xFF2C2C2E),
                    if (uiState.isMuted) Color.Black else Color.White,
                    boundService != null,
                    64.dp
                )
                CallBtn(
                    HugeIcons.VolumeHigh,
                    "免提",
                    { boundService?.toggleSpeaker() },
                    if (uiState.isSpeakerOn) Color.White else Color(0xFF2C2C2E),
                    if (uiState.isSpeakerOn) Color.Black else Color.White,
                    boundService != null,
                    64.dp
                )
                CallBtn(
                    HugeIcons.CallEnd01,
                    "挂断",
                    { hangUpAndBack() },
                    ColorHangUp,
                    Color.White,
                    true,
                    64.dp
                )
            }
        }
    }
}

@Composable
private fun CameraPreview(
    isFrontCamera: Boolean,
    modifier: Modifier = Modifier,
    onFrame: (ByteArray) -> Unit = {}
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    // 回调会随重组换新，分析器里读最新的一份，免得重新绑定摄像头
    val currentOnFrame by rememberUpdatedState(onFrame)

    // 预览和抽帧同一个 CameraX 会话一起绑：之前预览占着摄像头、
    // 服务再用 Camera2 单独拍照取帧，互相抢、帧基本取不到，他看不到画面。
    // 只在前后摄像头切换时重新绑定。
    DisposableEffect(isFrontCamera, lifecycleOwner) {
        var disposed = false
        var boundUseCases: List<androidx.camera.core.UseCase> = emptyList()
        val analysisExecutor = Executors.newSingleThreadExecutor()
        var lastFrameAtMs = 0L
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        cameraProviderFuture.addListener({
            if (disposed) return@addListener
            val cameraProvider = runCatching { cameraProviderFuture.get() }.getOrNull()
                ?: return@addListener
            val preview = Preview.Builder().build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }
            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(android.util.Size(1280, 720))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { useCase ->
                    useCase.setAnalyzer(analysisExecutor) { image ->
                        try {
                            val now = System.currentTimeMillis()
                            // 抽帧节流：服务 3 秒取一帧，推太勤只费电
                            if (now - lastFrameAtMs >= 500) {
                                lastFrameAtMs = now
                                imageProxyToJpeg(image)?.let { currentOnFrame(it) }
                            }
                        } catch (_: Exception) {
                        } finally {
                            image.close()
                        }
                    }
                }
            val cameraSelector = if (isFrontCamera) {
                CameraSelector.DEFAULT_FRONT_CAMERA
            } else {
                CameraSelector.DEFAULT_BACK_CAMERA
            }
            runCatching {
                cameraProvider.bindToLifecycle(
                    lifecycleOwner, cameraSelector, preview, analysis
                )
                boundUseCases = listOf(preview, analysis)
            }.onFailure { error ->
                android.util.Log.w(
                    "VoiceCallPage",
                    "预览+抽帧双绑失败，退回只预览: " + error.message
                )
                // 个别机型不支持预览+分析双绑：退回只预览，取帧走服务拍照回退
                runCatching {
                    cameraProvider.bindToLifecycle(lifecycleOwner, cameraSelector, preview)
                    boundUseCases = listOf(preview)
                }
            }
        }, ContextCompat.getMainExecutor(context))
        onDispose {
            disposed = true
            if (boundUseCases.isNotEmpty()) {
                runCatching {
                    ProcessCameraProvider.getInstance(context).get()
                        .unbind(*boundUseCases.toTypedArray())
                }
            }
            analysisExecutor.shutdown()
        }
    }

    AndroidView(factory = { previewView }, modifier = modifier)
}

/** ImageAnalysis 的 YUV 帧转 JPEG：缩到长边 720、按传感器方向转正，够视觉模型看。 */
private fun imageProxyToJpeg(image: ImageProxy): ByteArray? {
    if (image.format != ImageFormat.YUV_420_888) return null
    // NV21 色度平面要求偶数尺寸，奇数帧直接放弃这一帧
    val width = image.width - (image.width % 2)
    val height = image.height - (image.height % 2)
    if (width <= 0 || height <= 0) return null
    // NV21 精确尺寸：Y 平面 width*height + VU 交错 width*height/2。
    // 之前整段拷 Y 平面再因 rowStride != width 放弃整帧：很多机型
    // rowStride 带填充（>width），帧帧被丢、回退拍照又和预览抢摄像头，
    // 结果就是预览正常但他永远看不到。现在逐行按 stride 拷。
    if (image.planes.size < 3) return null
    val nv21 = ByteArray(width * height * 3 / 2)
    val yPlane = image.planes[0]
    val yBuffer = yPlane.buffer.duplicate()
    var offset = 0
    for (row in 0 until height) {
        val rowStart = row * yPlane.rowStride
        if (yPlane.pixelStride == 1) {
            if (rowStart + width > yBuffer.limit()) return null
            yBuffer.position(rowStart)
            yBuffer.get(nv21, offset, width)
            offset += width
        } else {
            // 少数机型 Y 平面 pixelStride > 1，整行拷会把填充当像素
            for (col in 0 until width) {
                val index = rowStart + col * yPlane.pixelStride
                if (index >= yBuffer.limit()) return null
                nv21[offset++] = yBuffer.get(index)
            }
        }
    }
    val uPlane = image.planes[1]
    val vPlane = image.planes[2]
    val chromaWidth = width / 2
    val chromaHeight = height / 2
    for (row in 0 until chromaHeight) {
        for (col in 0 until chromaWidth) {
            val vIndex = row * vPlane.rowStride + col * vPlane.pixelStride
            val uIndex = row * uPlane.rowStride + col * uPlane.pixelStride
            if (vIndex >= vPlane.buffer.limit() ||
                uIndex >= uPlane.buffer.limit()
            ) return null
            nv21[offset++] = vPlane.buffer.get(vIndex)
            nv21[offset++] = uPlane.buffer.get(uIndex)
        }
    }
    val yuv = YuvImage(nv21, ImageFormat.NV21, width, height, null)
    val out = ByteArrayOutputStream()
    if (!yuv.compressToJpeg(Rect(0, 0, width, height), 80, out)) return null
    var jpeg = out.toByteArray()
    val rotation = image.imageInfo.rotationDegrees
    val longSide = maxOf(width, height)
    if (rotation != 0 || longSide > 720) {
        val bitmap = android.graphics.BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            ?: return jpeg
        val scale = if (longSide > 720) 720f / longSide else 1f
        val matrix = Matrix().apply {
            postRotate(rotation.toFloat())
            postScale(scale, scale)
        }
        val transformed = Bitmap.createBitmap(
            bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true
        )
        val scaledOut = ByteArrayOutputStream()
        transformed.compress(Bitmap.CompressFormat.JPEG, 75, scaledOut)
        jpeg = scaledOut.toByteArray()
        if (transformed !== bitmap) transformed.recycle()
        bitmap.recycle()
    }
    return jpeg
}

/**
 * 通话界面只显示正文：他的 markdown/thinking/代码全部过滤；
 * 她自己说/打的字原样显示。原文仍在上下文与通话记录中，不在这里改动。
 */
private fun dialogueDisplayText(line: DialogueLine): String {
    val withoutMonologue = line.text.trimStart()
        .removePrefix("[独白]")
        .removePrefix("【独白】")
    return if (line.speaker == "user") {
        withoutMonologue.trim()
    } else {
        // 情绪标签在独白前缀前面时，clean 后再剥一次，别把 [独白] 露给她看
        cleanCallDisplayText(withoutMonologue).trimStart()
            .removePrefix("[独白]")
            .removePrefix("【独白】")
            .trim()
    }
}

@Composable
private fun DialogueBubble(line: DialogueLine) {
    // 字幕式纯文本（参考图）：他的话白色大字靠左，她的话灰字靠右，无气泡
    val isUser = line.speaker == "user"
    val displayText = remember(line.speaker, line.text) { dialogueDisplayText(line) }
    if (displayText.isBlank()) return
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
    ) {
        if (line.isMonologue) {
            Text(
                "独白",
                color = ColorMonologue.copy(alpha = 0.6f),
                fontSize = 10.sp,
                modifier = Modifier.padding(bottom = 2.dp)
            )
        }
        Text(
            text = displayText,
            color = when {
                line.isMonologue -> ColorMonologue
                isUser -> ColorTextSecondary
                else -> ColorTextPrimary
            },
            fontSize = if (isUser) 15.sp else 18.sp,
            lineHeight = if (isUser) 21.sp else 26.sp,
            fontStyle = if (line.isMonologue) FontStyle.Italic else FontStyle.Normal,
            modifier = Modifier
                .padding(horizontal = 8.dp, vertical = 2.dp)
                .widthIn(max = 320.dp)
        )
    }
}

@Composable
private fun CallBtn(
    icon: androidx.compose.ui.graphics.vector.ImageVector, 
    label: String, 
    onClick: () -> Unit, 
    bg: Color, 
    tint: Color, 
    enabled: Boolean, 
    size: Dp = 48.dp
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Surface(
            onClick = onClick, 
            shape = CircleShape,
            color = if (enabled) bg else bg.copy(alpha = 0.2f),
            modifier = Modifier.size(size), 
            enabled = enabled
        ) {
            Box(
                modifier = Modifier.fillMaxSize(), 
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    icon, 
                    label, 
                    tint = if (enabled) tint else tint.copy(alpha = 0.3f), 
                    modifier = Modifier.size(size * 0.4f)
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        Text(
            label, 
            color = if (enabled) ColorTextSecondary else ColorTextDim, 
            fontSize = 13.sp
        )
    }
}

/**
 * 助手头像：等待接听页大圆角方块，通话中圆形（circular），没上传头像时字母/表情占位。
 */
@Composable
internal fun CallAvatar(name: String, avatar: Avatar?, size: Dp, circular: Boolean = false) {
    val shape = if (circular) CircleShape else RoundedCornerShape(40.dp)
    Box(
        modifier = Modifier
            .size(size)
            .clip(shape)
            .border(1.dp, Color.White.copy(alpha = 0.18f), shape)
            .background(Color.White.copy(alpha = 0.08f)),
        contentAlignment = Alignment.Center
    ) {
        when (avatar) {
            is Avatar.Image -> AsyncImage(
                model = avatar.url,
                contentDescription = name,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
            is Avatar.Emoji -> Text(avatar.content, fontSize = (size.value * 0.4f).sp)
            else -> Text(
                name.ifBlank { "Eli" }.firstOrNull()?.toString()?.uppercase() ?: "E",
                color = ColorTextPrimary,
                fontSize = (size.value * 0.4f).sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun SmallCallPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    active: Boolean,
    enabled: Boolean,
    onClick: () -> Unit
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = if (active) Color.White.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.12f),
        enabled = enabled
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
        ) {
            Icon(icon, label, tint = Color.White, modifier = Modifier.size(16.dp))
            Text(label, color = ColorTextSecondary, fontSize = 12.sp)
        }
    }
}

private fun statusText(s: VoiceCallStatus) = when (s) {
    VoiceCallStatus.Idle -> "准备中"
    VoiceCallStatus.Calling -> "正在呼叫"
    VoiceCallStatus.Listening -> "听你说"
    VoiceCallStatus.Processing -> "在想..."
    VoiceCallStatus.Speaking -> "在说..."
    VoiceCallStatus.Error -> "出错了"
}
