package com.aiutil.videodownloader.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aiutil.videodownloader.App
import com.aiutil.videodownloader.BuildConfig
import com.aiutil.videodownloader.ai.OnDeviceModelManager
import com.aiutil.videodownloader.core.SiteAccessManager
import com.aiutil.videodownloader.ui.components.UpdateCenterCard
import com.aiutil.videodownloader.update.UpdateUiState
import kotlinx.coroutines.launch

@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val updateState by App.updater.state.collectAsStateWithLifecycle()
    val autoCheckUpdate by App.settings.autoCheckUpdateOnLaunch.collectAsStateWithLifecycle()
    val wifiOnly by App.settings.wifiOnly.collectAsStateWithLifecycle()
    val antiDpiEnabled by App.settings.antiDpiEnabled.collectAsStateWithLifecycle()
    val siteAccessStatus by SiteAccessManager.statusText.collectAsStateWithLifecycle()
    val autoPreTranslate by App.settings.autoPreTranslate.collectAsStateWithLifecycle()
    val geminiApiKey by App.settings.geminiApiKey.collectAsStateWithLifecycle()
    val sourceLangCode by App.settings.sourceLangCode.collectAsStateWithLifecycle()
    val modelState by OnDeviceModelManager.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var showGeminiKey by remember { mutableStateOf(false) }
    var showUpdateCategory by rememberSaveable { mutableStateOf(false) }

    BackHandler(enabled = showUpdateCategory) {
        showUpdateCategory = false
    }

    if (showUpdateCategory) {
        LazyColumn(
            modifier = modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            item {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    IconButton(onClick = { showUpdateCategory = false }) {
                        Icon(
                            imageVector = Icons.Default.ChevronLeft,
                            contentDescription = "설정으로 돌아가기",
                        )
                    }
                    Text(
                        text = "업데이트",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.ExtraBold,
                    )
                }
            }

            item {
                UpdateCenterCard(
                    updateState = updateState,
                    autoCheckOnLaunch = autoCheckUpdate,
                    onCheckUpdate = { App.updater.checkForUpdate(silentIfUpToDate = false) },
                    onStartUpdate = { info -> App.updater.startDownloadAndInstall(info) },
                    onRetryInstall = { info, path -> App.updater.triggerInstallAgain(info, path) },
                    onOpenPermissionSettings = { App.updater.openUnknownSourcesSettings(context) },
                    onToggleAutoCheck = { checked -> App.settings.setAutoCheckUpdateOnLaunch(checked) },
                )
            }

            item { Spacer(modifier = Modifier.height(32.dp)) }
        }
        return
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        item {
            Text(
                text = "설정",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.ExtraBold,
            )
        }

        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "네트워크 · 접속 설정",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "접속 차단 우회 (보안 DNS · SNI 분할)",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "통신사 DNS/SNI 차단으로 열리지 않는 사이트에 DoH와 TLS 분할로 안전하게 접속합니다.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            Text(
                                text = "상태: $siteAccessStatus",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (antiDpiEnabled) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                        }
                        Switch(
                            checked = antiDpiEnabled,
                            onCheckedChange = { enabled ->
                                App.settings.setAntiDpiEnabled(enabled)
                                SiteAccessManager.apply(context, enabled)
                            },
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Wi-Fi에서만 다운로드",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "모바일 데이터로 전환되면 진행 중인 다운로드를 자동으로 일시정지합니다.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = wifiOnly,
                            onCheckedChange = { App.settings.setWifiOnly(it) },
                        )
                    }
                }
            }
        }

        item {
            OutlinedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "AI 자동 자막 생성 (무료 온디바이스)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "다운로드 시 한국어 자막 자동 생성",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "일본어·중국어·영어 영상만 기기 내부에서 무료로 전사·번역해 .ko.srt를 저장합니다. 한국어 및 기타 언어는 자동 스킵됩니다.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = autoPreTranslate,
                            onCheckedChange = { App.settings.setAutoPreTranslate(it) },
                        )
                    }

                    when (val ms = modelState) {
                        is OnDeviceModelManager.ModelState.Ready -> {
                            val mb = ms.paths.totalSizeBytes / (1024 * 1024)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "음성인식 모델 설치됨 (${mb}MB · 무제한 무료)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                OutlinedButton(
                                    onClick = {
                                        scope.launch { OnDeviceModelManager.deleteModels(context) }
                                    },
                                ) { Text("삭제") }
                            }
                        }

                        is OnDeviceModelManager.ModelState.Downloading -> {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = ms.phase,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                                LinearProgressIndicator(
                                    progress = { ms.progress.coerceIn(0f, 1f) },
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        }

                        is OnDeviceModelManager.ModelState.Error -> {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = "모델 오류: ${ms.message}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                                Button(
                                    onClick = {
                                        scope.launch {
                                            runCatching { OnDeviceModelManager.ensureModelsReady(context) }
                                        }
                                    },
                                ) { Text("모델 다시 받기 (~160MB)") }
                            }
                        }

                        OnDeviceModelManager.ModelState.NotInstalled -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "모델 미설치 (첫 번역 시 자동 설치)",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.weight(1f),
                                )
                                Button(
                                    onClick = {
                                        scope.launch {
                                            runCatching { OnDeviceModelManager.ensureModelsReady(context) }
                                        }
                                    },
                                ) { Text("지금 받기 (~160MB)") }
                            }
                        }
                    }

                    Text(
                        text = "영상 원본 언어 (알면 고정 권장)",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        listOf(
                            "auto" to "자동 감지",
                            "ja" to "일본어 고정",
                            "zh" to "중국어 고정",
                            "en" to "영어 고정",
                        ).forEach { (code, label) ->
                            FilterChip(
                                selected = sourceLangCode == code,
                                onClick = { App.settings.setSourceLangCode(code) },
                                label = { Text(label) },
                            )
                        }
                    }

                    OutlinedTextField(
                        value = geminiApiKey,
                        onValueChange = { App.settings.setGeminiApiKey(it) },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Gemini API 키 (선택 · 문맥 번역 보강용)") },
                        placeholder = { Text("비워두면 100% 무료 온디바이스로 동작") },
                        singleLine = true,
                        visualTransformation = if (showGeminiKey) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            TextButton(onClick = { showGeminiKey = !showGeminiKey }) {
                                Text(if (showGeminiKey) "숨김" else "보기")
                            }
                        },
                    )
                }
            }
        }

        // 업데이트 카테고리 진입 항목
        item {
            val statusBadge = when (val st = updateState) {
                is UpdateUiState.UpdateAvailable -> "새 버전 v${st.info.versionName}"
                is UpdateUiState.Downloading -> "다운로드 ${(st.progressFraction * 100).toInt()}%"
                is UpdateUiState.NeedsInstallPermission -> "설치 권한 필요"
                is UpdateUiState.ReadyToInstall -> "설치 준비됨"
                is UpdateUiState.Checking -> "확인 중..."
                else -> "v${BuildConfig.VERSION_NAME}"
            }
            val highlightBadge = updateState is UpdateUiState.UpdateAvailable ||
                updateState is UpdateUiState.Downloading ||
                updateState is UpdateUiState.NeedsInstallPermission ||
                updateState is UpdateUiState.ReadyToInstall

            OutlinedCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { showUpdateCategory = true },
                shape = RoundedCornerShape(16.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.SystemUpdate,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "업데이트",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "최신 버전 확인 · 원터치 인앱 업데이트",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Surface(
                        color = if (highlightBadge) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        shape = RoundedCornerShape(999.dp),
                    ) {
                        Text(
                            text = statusBadge,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = if (highlightBadge) {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                        )
                    }
                    Icon(
                        imageVector = Icons.Default.ChevronRight,
                        contentDescription = "열기",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item { Spacer(modifier = Modifier.height(32.dp)) }
    }
}
