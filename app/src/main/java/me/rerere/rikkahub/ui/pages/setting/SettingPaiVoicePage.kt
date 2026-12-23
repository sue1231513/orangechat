package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.voice.PaiVoiceConfig
import java.util.Locale

/**
 * PaiVoice 通话设置：聊天页「+」里的语音/视频通话走这个服务。
 *
 * 这里只配 ASR/TTS。对话模型不单独设置：通话连当前聊天窗口，
 * 直接用当前窗口的模型和最近对话延续聊。全部只存在手机本地，密钥只在
 * 通话开始时随 start 消息发给自己的 PaiVoice 服务器，不发给第三方。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingPaiVoicePage() {
    val context = LocalContext.current
    val saved = remember { PaiVoiceConfig.load(context) }

    // 服务连接
    var url by remember { mutableStateOf(saved.url) }
    var token by remember { mutableStateOf(saved.token) }
    var allowSelfSigned by remember { mutableStateOf(saved.allowSelfSignedCert) }

    // ASR（语音转文字）
    var asrProvider by remember { mutableStateOf(saved.asrProvider) }
    var asrUrl by remember { mutableStateOf(saved.asrUrl) }
    var asrApiKey by remember { mutableStateOf(saved.asrApiKey) }
    var asrModel by remember { mutableStateOf(saved.asrModel) }

    // TTS（ElevenLabs 语音合成）
    var ttsUrl by remember { mutableStateOf(saved.ttsUrl) }
    var ttsApiKey by remember { mutableStateOf(saved.ttsApiKey) }
    var ttsVoiceId by remember { mutableStateOf(saved.ttsVoiceId) }
    var ttsModel by remember { mutableStateOf(saved.ttsModel) }
    var ttsStability by remember { mutableFloatStateOf(saved.ttsStability) }
    var ttsSimilarityBoost by remember { mutableFloatStateOf(saved.ttsSimilarityBoost) }
    var ttsStyle by remember { mutableFloatStateOf(saved.ttsStyle) }
    var ttsSpeed by remember { mutableFloatStateOf(saved.ttsSpeed) }
    var ttsUseSpeakerBoost by remember { mutableStateOf(saved.ttsUseSpeakerBoost) }


    var savedHint by remember { mutableStateOf(false) }
    var urlError by remember { mutableStateOf(false) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

    // 任何一处改动都撤掉「已保存」提示，避免误以为改完就存了。
    fun touched() {
        savedHint = false
    }

    // 离开页面自动保存：填了钥匙忘了点保存就返回，不再白填。
    // 地址格式明显写错时不覆盖之前存好的。
    val latestConfig by rememberUpdatedState(
        PaiVoiceConfig(
            url = url,
            token = token,
            allowSelfSignedCert = allowSelfSigned,
            asrProvider = asrProvider,
            asrUrl = asrUrl,
            asrApiKey = asrApiKey,
            asrModel = asrModel,
            ttsUrl = ttsUrl,
            ttsApiKey = ttsApiKey,
            ttsVoiceId = ttsVoiceId,
            ttsModel = ttsModel,
            ttsStability = ttsStability,
            ttsSimilarityBoost = ttsSimilarityBoost,
            ttsStyle = ttsStyle,
            ttsSpeed = ttsSpeed,
            ttsUseSpeakerBoost = ttsUseSpeakerBoost,
        )
    )
    DisposableEffect(Unit) {
        onDispose {
            val cfg = latestConfig
            val trimmedUrl = cfg.url.trim()
            if (trimmedUrl.isEmpty() ||
                trimmedUrl.startsWith("ws://") ||
                trimmedUrl.startsWith("wss://")
            ) {
                PaiVoiceConfig.save(context, cfg)
            }
        }
    }

    Scaffold(
        topBar = {
            LargeTopAppBar(
                title = { Text("PaiVoice 通话") },
                navigationIcon = { BackButton() },
                scrollBehavior = scrollBehavior,
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                text = "聊天页「+」里的语音通话 / 视频通话会连到这里的 PaiVoice 服务。" +
                    "对话直接用当前聊天窗口的模型、延续当前窗口的对话，不用在这里另选；" +
                    "密钥只存在手机本地，通话开始时发给你的服务器。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // ------------------------------------------------ 服务连接
            SectionTitle("服务连接")

            OutlinedTextField(
                value = url,
                onValueChange = { url = it; urlError = false; touched() },
                label = { Text("服务地址（wss://…）") },
                placeholder = { Text(PaiVoiceConfig.DEFAULT_URL) },
                supportingText = if (urlError) {
                    { Text("地址要以 ws:// 或 wss:// 开头，留空恢复默认") }
                } else {
                    null
                },
                isError = urlError,
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            SecretTextField(
                value = token,
                onValueChange = { token = it; touched() },
                label = "Token（可选，服务器设了才填）",
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("允许自签名证书", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "自己的服务器用自签名证书时需要打开；" +
                            "有正规证书就关掉，更安全。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = allowSelfSigned,
                    onCheckedChange = { allowSelfSigned = it; touched() },
                )
            }

            HorizontalDivider()

            // ------------------------------------------------ ASR
            SectionTitle("ASR 语音识别")
            Text(
                text = "把你说的话转成文字。提供商、地址、模型、密钥都可以自己填，" +
                    "选一家只是预填它家的默认地址和模型，填完还能改。" +
                    "百炼模型随便填，比如 qwen-audio-3.1-asr-flash-streaming、" +
                    "fun-asr-realtime、paraformer-realtime-v2、qwen3-asr-flash-realtime，" +
                    "协议会自动适配；选百炼时通话走手机本地识别。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            AsrProviderOption(
                label = "阿里云百炼",
                selected = asrProvider == PaiVoiceConfig.ASR_PROVIDER_BAILIAN,
            ) {
                // 已选中的再点一次不能把自己改过的地址/模型冲回默认
                if (asrProvider != PaiVoiceConfig.ASR_PROVIDER_BAILIAN) {
                    asrProvider = PaiVoiceConfig.ASR_PROVIDER_BAILIAN
                    asrUrl = PaiVoiceConfig.asrDefaultUrl(asrProvider)
                    asrModel = PaiVoiceConfig.asrDefaultModel(asrProvider)
                    touched()
                }
            }
            AsrProviderOption(
                label = "Groq",
                selected = asrProvider == PaiVoiceConfig.ASR_PROVIDER_GROQ,
            ) {
                // 已选中的再点一次不能把自己改过的地址/模型冲回默认
                if (asrProvider != PaiVoiceConfig.ASR_PROVIDER_GROQ) {
                    asrProvider = PaiVoiceConfig.ASR_PROVIDER_GROQ
                    asrUrl = PaiVoiceConfig.asrDefaultUrl(asrProvider)
                    asrModel = PaiVoiceConfig.asrDefaultModel(asrProvider)
                    touched()
                }
            }
            AsrProviderOption(
                label = "硅基流动",
                selected = asrProvider == PaiVoiceConfig.ASR_PROVIDER_SILICONFLOW,
            ) {
                // 已选中的再点一次不能把自己改过的地址/模型冲回默认
                if (asrProvider != PaiVoiceConfig.ASR_PROVIDER_SILICONFLOW) {
                    asrProvider = PaiVoiceConfig.ASR_PROVIDER_SILICONFLOW
                    asrUrl = PaiVoiceConfig.asrDefaultUrl(asrProvider)
                    asrModel = PaiVoiceConfig.asrDefaultModel(asrProvider)
                    touched()
                }
            }
            AsrProviderOption(
                label = "自定义",
                selected = asrProvider == PaiVoiceConfig.ASR_PROVIDER_CUSTOM,
            ) {
                // 自定义没有默认地址/模型，保留当前填的，方便在现有基础上改。
                asrProvider = PaiVoiceConfig.ASR_PROVIDER_CUSTOM
                touched()
            }

            OutlinedTextField(
                value = asrUrl,
                onValueChange = { asrUrl = it; touched() },
                label = { Text("ASR 接口地址") },
                placeholder = { Text("https://…/v1") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            SecretTextField(
                value = asrApiKey,
                onValueChange = { asrApiKey = it; touched() },
                label = "ASR 密钥",
            )

            OutlinedTextField(
                value = asrModel,
                onValueChange = { asrModel = it; touched() },
                label = { Text("ASR 模型") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            HorizontalDivider()

            // ------------------------------------------------ TTS
            SectionTitle("TTS 语音合成（ElevenLabs）")
            Text(
                text = "把回复读出声。声音 ID 在 ElevenLabs 的 Voices 页面里复制。" +
                    "情绪标签只有 eleven_v4_turbo / eleven_v4 / eleven_v3 能演出来；" +
                    "v4 没有语速参数，语速靠本地播放速度实现，照样有效。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = ttsUrl,
                onValueChange = { ttsUrl = it; touched() },
                label = { Text("TTS 接口地址") },
                placeholder = { Text(PaiVoiceConfig.TTS_DEFAULT_URL) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            SecretTextField(
                value = ttsApiKey,
                onValueChange = { ttsApiKey = it; touched() },
                label = "TTS 密钥",
            )

            OutlinedTextField(
                value = ttsVoiceId,
                onValueChange = { ttsVoiceId = it; touched() },
                label = { Text("声音 ID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = ttsModel,
                onValueChange = { ttsModel = it; touched() },
                label = { Text("TTS 模型") },
                placeholder = { Text(PaiVoiceConfig.TTS_DEFAULT_MODEL) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            SliderRow(
                label = "稳定性",
                hint = "越低越有感情起伏，越高越平稳",
                value = ttsStability,
                valueRange = 0f..1f,
                onValueChange = { ttsStability = it; touched() },
            )
            SliderRow(
                label = "相似度",
                hint = "越高越贴近原声音色",
                value = ttsSimilarityBoost,
                valueRange = 0f..1f,
                onValueChange = { ttsSimilarityBoost = it; touched() },
            )
            SliderRow(
                label = "风格",
                hint = "风格夸张程度，0 是不夸张",
                value = ttsStyle,
                valueRange = 0f..1f,
                onValueChange = { ttsStyle = it; touched() },
            )
            SliderRow(
                label = "语速",
                hint = "1.00 是原速",
                value = ttsSpeed,
                valueRange = 0.7f..1.2f,
                onValueChange = { ttsSpeed = it; touched() },
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("说话人增强", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "打开声音更清晰、更靠前。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = ttsUseSpeakerBoost,
                    onCheckedChange = { ttsUseSpeakerBoost = it; touched() },
                )
            }

            // ------------------------------------------------ 通话悬浮球
            SectionTitle("通话悬浮球")
            Text(
                text = "通话中切去别的软件时，屏幕上会挂一个可拖动的悬浮球显示通话时长，" +
                    "点它回通话界面。需要系统「显示在其他应用上层」权限，没给悬浮球不会出现。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M &&
                !android.provider.Settings.canDrawOverlays(context)
            ) {
                Button(
                    onClick = {
                        runCatching {
                            context.startActivity(
                                android.content.Intent(
                                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    android.net.Uri.parse("package:" + context.packageName),
                                )
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("去开启悬浮窗权限")
                }
            } else {
                Text(
                    text = "悬浮窗权限已开启。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            // ------------------------------------------------ 保存
            Button(
                onClick = {
                    // 地址写错（比如贴成 https://）存下去通话必连不上，保存前拦住
                    val trimmedUrl = url.trim()
                    if (trimmedUrl.isNotEmpty() &&
                        !trimmedUrl.startsWith("ws://") &&
                        !trimmedUrl.startsWith("wss://")
                    ) {
                        urlError = true
                        savedHint = false
                        return@Button
                    }
                    urlError = false
                    PaiVoiceConfig.save(
                        context,
                        PaiVoiceConfig(
                            url = url,
                            token = token,
                            allowSelfSignedCert = allowSelfSigned,
                            asrProvider = asrProvider,
                            asrUrl = asrUrl,
                            asrApiKey = asrApiKey,
                            asrModel = asrModel,
                            ttsUrl = ttsUrl,
                            ttsApiKey = ttsApiKey,
                            ttsVoiceId = ttsVoiceId,
                            ttsModel = ttsModel,
                            ttsStability = ttsStability,
                            ttsSimilarityBoost = ttsSimilarityBoost,
                            ttsStyle = ttsStyle,
                            ttsSpeed = ttsSpeed,
                            ttsUseSpeakerBoost = ttsUseSpeakerBoost,
                        ),
                    )
                    // 保存后回显真正存下的值（清空的地址/模型会恢复默认）
                    val reloaded = PaiVoiceConfig.load(context)
                    url = reloaded.url
                    token = reloaded.token
                    allowSelfSigned = reloaded.allowSelfSignedCert
                    asrProvider = reloaded.asrProvider
                    asrUrl = reloaded.asrUrl
                    asrApiKey = reloaded.asrApiKey
                    asrModel = reloaded.asrModel
                    ttsUrl = reloaded.ttsUrl
                    ttsApiKey = reloaded.ttsApiKey
                    ttsVoiceId = reloaded.ttsVoiceId
                    ttsModel = reloaded.ttsModel
                    ttsStability = reloaded.ttsStability
                    ttsSimilarityBoost = reloaded.ttsSimilarityBoost
                    ttsStyle = reloaded.ttsStyle
                    ttsSpeed = reloaded.ttsSpeed
                    ttsUseSpeakerBoost = reloaded.ttsUseSpeakerBoost
                    savedHint = true
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("保存")
            }

            if (savedHint) {
                Text(
                    text = "已保存，下次通话生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
        }
    }
}

/** 分节小标题：服务连接 / ASR / TTS。 */
@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.titleMedium,
        color = MaterialTheme.colorScheme.primary,
    )
}

/** ASR 提供商单选项，整行可点。 */
@Composable
private fun AsrProviderOption(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.padding(start = 8.dp),
        )
    }
}

/** 密钥输入框：默认密码遮罩，右侧可切换显示/隐藏，每个框各自记状态。 */
@Composable
private fun SecretTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
) {
    var show by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (show) VisualTransformation.None
        else PasswordVisualTransformation(),
        trailingIcon = {
            TextButton(onClick = { show = !show }) {
                Text(if (show) "隐藏" else "显示")
            }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

/** TTS 参数滑杆行：名称 + 说明 + 当前值，下面一条滑杆。 */
@Composable
private fun SliderRow(
    label: String,
    hint: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyLarge)
                Text(
                    text = hint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Text(
                text = String.format(Locale.US, "%.2f", value),
                style = MaterialTheme.typography.bodyLarge,
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
        )
    }
}
