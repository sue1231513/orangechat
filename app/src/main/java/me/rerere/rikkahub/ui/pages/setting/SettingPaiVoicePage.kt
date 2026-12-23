package me.rerere.rikkahub.ui.pages.setting

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import me.rerere.rikkahub.ui.components.nav.BackButton
import me.rerere.rikkahub.voice.PaiVoiceConfig

/**
 * PaiVoice 通话设置：聊天页「+」里的语音/视频通话走这个服务。
 * 地址和 token 只存在手机本地，token 只在通话开始时随 start 消息发给自己的服务器。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingPaiVoicePage() {
    val context = LocalContext.current
    val saved = remember { PaiVoiceConfig.load(context) }
    var url by remember { mutableStateOf(saved.url) }
    var token by remember { mutableStateOf(saved.token) }
    var allowSelfSigned by remember { mutableStateOf(saved.allowSelfSignedCert) }
    var showToken by remember { mutableStateOf(false) }
    var savedHint by remember { mutableStateOf(false) }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()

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
                text = "聊天页「+」里的语音通话 / 视频通话会连到这里的 PaiVoice 服务。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            OutlinedTextField(
                value = url,
                onValueChange = { url = it; savedHint = false },
                label = { Text("服务地址（wss://…）") },
                placeholder = { Text(PaiVoiceConfig.DEFAULT_URL) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = token,
                onValueChange = { token = it; savedHint = false },
                label = { Text("Token（可选，服务器设了才填）") },
                singleLine = true,
                visualTransformation = if (showToken) VisualTransformation.None
                else PasswordVisualTransformation(),
                trailingIcon = {
                    TextButton(onClick = { showToken = !showToken }) {
                        Text(if (showToken) "隐藏" else "显示")
                    }
                },
                modifier = Modifier.fillMaxWidth(),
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
                    onCheckedChange = { allowSelfSigned = it; savedHint = false },
                )
            }

            Button(
                onClick = {
                    PaiVoiceConfig.save(
                        context,
                        PaiVoiceConfig(
                            url = url,
                            token = token,
                            allowSelfSignedCert = allowSelfSigned,
                        ),
                    )
                    // 保存后回显真正存下的值（空地址会恢复默认）
                    val reloaded = PaiVoiceConfig.load(context)
                    url = reloaded.url
                    token = reloaded.token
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
