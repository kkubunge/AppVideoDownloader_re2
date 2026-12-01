package com.aiutil.videodownloader.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronLeft
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aiutil.videodownloader.App
import com.aiutil.videodownloader.BuildConfig
import com.aiutil.videodownloader.ui.components.UpdateCenterCard
import com.aiutil.videodownloader.update.UpdateUiState

@Composable
fun SettingsScreen(
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val updateState by App.updater.state.collectAsStateWithLifecycle()
    val autoCheckUpdate by App.settings.autoCheckUpdateOnLaunch.collectAsStateWithLifecycle()
    val wifiOnly by App.settings.wifiOnly.collectAsStateWithLifecycle()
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
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "다운로드 네트워크 설정",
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
