package com.aiutil.videodownloader.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.aiutil.videodownloader.BuildConfig
import com.aiutil.videodownloader.update.RemoteVersionInfo
import com.aiutil.videodownloader.update.UpdateUiState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun formatUpdateBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = bytes / 1024.0
    if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
    val mb = kb / 1024.0
    return String.format(Locale.US, "%.1f MB", mb)
}

private fun formatUpdateTime(millis: Long): String {
    return SimpleDateFormat("HH:mm", Locale.KOREA).format(Date(millis))
}

/**
 * 메인 화면 상단에 표시되는 원터치 인앱 업데이트 알림 배너.
 */
@Composable
fun UpdateBannerCard(
    updateState: UpdateUiState,
    skippedVersionCode: Int,
    onStartUpdate: (RemoteVersionInfo) -> Unit,
    onRetryInstall: (RemoteVersionInfo, String) -> Unit,
    onOpenPermissionSettings: () -> Unit,
    onSkipVersion: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    when (updateState) {
        is UpdateUiState.UpdateAvailable -> {
            if (updateState.info.versionCode == skippedVersionCode) return
            ElevatedCard(
                modifier = modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.SystemUpdate,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "새 업데이트 출시 · v${updateState.info.versionName}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                            )
                            if (updateState.info.releaseNotes.isNotBlank()) {
                                Text(
                                    text = updateState.info.releaseNotes,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = { onSkipVersion(updateState.info.versionCode) }) {
                            Text("나중에")
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Button(onClick = { onStartUpdate(updateState.info) }) {
                            Text("바로 업데이트")
                        }
                    }
                }
            }
        }

        is UpdateUiState.Downloading -> {
            ElevatedCard(
                modifier = modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val pct = (updateState.progressFraction * 100).toInt()
                    Text(
                        text = "업데이트 다운로드 중... ($pct%)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    LinearProgressIndicator(
                        progress = { updateState.progressFraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "${formatUpdateBytes(updateState.downloadedBytes)} / ${formatUpdateBytes(updateState.totalBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        is UpdateUiState.NeedsInstallPermission -> {
            ElevatedCard(
                modifier = modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "설치 권한 허용 후 즉시 업데이트됩니다",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "'출처를 알 수 없는 앱 설치'를 허용하면 이미 받아둔 APK로 바로 덮어쓰기 업데이트를 실행합니다.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        OutlinedButton(onClick = onOpenPermissionSettings) {
                            Text("권한 설정 열기")
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = {
                                onRetryInstall(updateState.info, updateState.downloadedApkPath)
                            },
                        ) {
                            Text("설치 실행")
                        }
                    }
                }
            }
        }

        is UpdateUiState.ReadyToInstall -> {
            ElevatedCard(
                modifier = modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "다운로드 완료 · v${updateState.info.versionName}",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                        )
                        Text(
                            text = "설치 창이 닫혔다면 오른쪽 버튼을 눌러 업데이트하세요.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Button(
                        onClick = {
                            onRetryInstall(updateState.info, updateState.downloadedApkPath)
                        },
                    ) {
                        Text("설치하기")
                    }
                }
            }
        }

        else -> Unit
    }
}

/**
 * 설정 화면 내 원터치 인앱 업데이트 센터 카드.
 */
@Composable
fun UpdateCenterCard(
    updateState: UpdateUiState,
    autoCheckOnLaunch: Boolean,
    onCheckUpdate: () -> Unit,
    onStartUpdate: (RemoteVersionInfo) -> Unit,
    onRetryInstall: (RemoteVersionInfo, String) -> Unit,
    onOpenPermissionSettings: () -> Unit,
    onToggleAutoCheck: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    ElevatedCard(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.SystemUpdate,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "원터치 인앱 업데이트",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "현재 설치 버전: v${BuildConfig.VERSION_NAME} (빌드 #${BuildConfig.VERSION_CODE} · ${BuildConfig.BUILD_ID})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Text(
                text = "GitHub에서 새 빌드가 완료되면 브라우저에서 다시 내려받을 필요 없이 여기서 바로 업데이트할 수 있습니다. 고정 서명 키를 사용하므로 기존에 저장한 북마크와 다운로드 이력이 그대로 유지됩니다.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            when (updateState) {
                is UpdateUiState.Idle -> {
                    Button(
                        onClick = onCheckUpdate,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(imageVector = Icons.Default.Refresh, contentDescription = null)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("최신 업데이트 확인")
                    }
                }

                is UpdateUiState.Checking -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text("GitHub 최신 릴리스 확인 중...")
                    }
                }

                is UpdateUiState.UpToDate -> {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.CheckCircle,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = "이미 최신 버전이 설치되어 있습니다. (${formatUpdateTime(updateState.checkedAtMillis)} 확인)",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    OutlinedButton(
                        onClick = onCheckUpdate,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("다시 확인")
                    }
                }

                is UpdateUiState.UpdateAvailable -> {
                    OutlinedCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = "새 버전 발견: v${updateState.info.versionName} (빌드 #${updateState.info.versionCode})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            if (updateState.info.publishedAt.isNotBlank()) {
                                Text(
                                    text = "빌드 시각: ${updateState.info.publishedAt}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (updateState.info.releaseNotes.isNotBlank()) {
                                Text(
                                    text = updateState.info.releaseNotes,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                    Button(
                        onClick = { onStartUpdate(updateState.info) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (updateState.info.apkSizeBytes > 0L) {
                                "다운로드 및 바로 업데이트 (${formatUpdateBytes(updateState.info.apkSizeBytes)})"
                            } else {
                                "다운로드 및 바로 업데이트"
                            },
                        )
                    }
                }

                is UpdateUiState.Downloading -> {
                    val pct = (updateState.progressFraction * 100).toInt()
                    Text(
                        text = "APK 다운로드 중... ($pct%)",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                    )
                    LinearProgressIndicator(
                        progress = { updateState.progressFraction },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = "${formatUpdateBytes(updateState.downloadedBytes)} / ${formatUpdateBytes(updateState.totalBytes)}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                is UpdateUiState.NeedsInstallPermission -> {
                    Text(
                        text = "다운로드가 완료되었습니다. '출처를 알 수 없는 앱 설치' 권한을 허용한 뒤 아래 설치 버튼을 눌러주세요.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onOpenPermissionSettings,
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("권한 설정 열기")
                        }
                        Button(
                            onClick = {
                                onRetryInstall(updateState.info, updateState.downloadedApkPath)
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("설치 실행")
                        }
                    }
                }

                is UpdateUiState.ReadyToInstall -> {
                    Button(
                        onClick = {
                            onRetryInstall(updateState.info, updateState.downloadedApkPath)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("내려받은 v${updateState.info.versionName} 설치 창 열기")
                    }
                }

                is UpdateUiState.Error -> {
                    Text(
                        text = updateState.message,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedButton(
                        onClick = onCheckUpdate,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("다시 시도")
                    }
                }
            }

            HorizontalDivider()

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "앱 시작 시 새 업데이트 자동 확인",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "새 빌드가 올라오면 화면 상단에 원터치 업데이트 배너를 띄웁니다.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = autoCheckOnLaunch,
                    onCheckedChange = onToggleAutoCheck,
                )
            }
        }
    }
}
