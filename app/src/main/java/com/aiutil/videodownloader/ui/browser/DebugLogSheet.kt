package com.aiutil.videodownloader.ui.browser

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 기기에서 바로 볼 수 있는 사이트 진단 및 동작 기록 시트.
 *
 * 영상이 감지되지 않거나 재생·음성이 이상할 때 '현재 사이트 진단'을 누르면
 * 페이지 구조, 네트워크 후보, HLS 플레이리스트 및 첫 조각 정보를 자동으로 조사해 기록한다.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DebugLogSheet(
    lines: List<String>,
    diagnosing: Boolean,
    onDiagnose: () -> Unit,
    onCopy: () -> Unit,
    /** index번째 조각을 복사하고 전체 조각 수를 돌려준다. */
    onCopyChunk: (Int) -> Int,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var next by remember { mutableIntStateOf(0) }
    var total by remember { mutableIntStateOf(1) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 20.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("사이트 진단 · 동작 기록 ${lines.size}줄", style = MaterialTheme.typography.titleMedium)
            TextButton(onClick = onClear) { Text("지우기") }
        }
        HorizontalDivider()

        if (lines.isEmpty()) {
            Text(
                text = "아직 기록이 없습니다.\n아래 '현재 사이트 진단'을 누르거나 영상을 받아 본 뒤 확인해 주세요.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(20.dp),
            )
        } else {
            LazyColumn(
                modifier = Modifier.heightIn(max = 420.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            ) {
                items(lines) { line ->
                    Text(
                        text = line,
                        // 숫자와 주소가 많아 고정폭이 읽기 쉽다.
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }

        HorizontalDivider()

        Column(
            Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(20.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedButton(
                    onClick = onDiagnose,
                    enabled = !diagnosing,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (diagnosing) "진단 중…" else "현재 사이트 진단")
                }
                Button(
                    onClick = {
                        total = onCopyChunk(next)
                        next = if (next + 1 >= total) 0 else next + 1
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (total > 1) "분할 복사 ${next + 1}/$total" else "복사")
                }
            }
            OutlinedButton(
                onClick = onCopy,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
            ) {
                Text("전체 한 번에 복사")
            }
            Text(
                text = "붙여 넣기 글자 수 제한이 있으면 '분할 복사'를 눌러 1/N, 2/N… 순서대로 붙여 넣어 주세요. (조각당 3000자 이내)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}
