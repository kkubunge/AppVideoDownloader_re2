package com.aiutil.videodownloader.core

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 앱 안에서 바로 보고 복사할 수 있는 기록.
 *
 * logcat은 PC와 개발자 도구가 있어야 볼 수 있다. 기기에서 바로 확인하고 그대로
 * 붙여 넣을 수 있어야 무엇이 잘못됐는지 주고받을 수 있다.
 */
object DebugLog {

    private const val MAX_LINES = 400
    private val stamp = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    private val buffer = ArrayDeque<String>()
    private val _lines = MutableStateFlow<List<String>>(emptyList())
    val lines: StateFlow<List<String>> = _lines.asStateFlow()

    fun log(tag: String, message: String) {
        Log.d("VDL/$tag", message)
        synchronized(buffer) {
            buffer.addLast("${stamp.format(Date())} [$tag] $message")
            while (buffer.size > MAX_LINES) buffer.removeFirst()
            _lines.value = buffer.toList()
        }
    }

    fun clear() {
        synchronized(buffer) {
            buffer.clear()
            _lines.value = emptyList()
        }
    }

    /**
     * 글자 수 제한(붙여 넣기 한도)이 있는 곳에 나눠 보내기 위한 조각.
     * 줄 단위로 끊어 각 조각이 [maxChars]자를 넘지 않게 하며, 긴 한 줄은 잘라서 나눈다.
     */
    fun dumpChunks(maxChars: Int = 3000): List<String> {
        val lines = synchronized(buffer) { buffer.toList() }
        if (lines.isEmpty()) return listOf("기록 없음")
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        for (raw in lines) {
            var line = raw
            while (line.length > maxChars) {
                if (cur.isNotEmpty()) { out += cur.toString(); cur.clear() }
                out += line.substring(0, maxChars)
                line = line.substring(maxChars)
            }
            if (cur.length + line.length + 1 > maxChars) { out += cur.toString(); cur.clear() }
            if (cur.isNotEmpty()) cur.append('\n')
            cur.append(line)
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out
    }

    /** 통째로 복사해 공유하기 위한 형태. */
    fun dump(): String = synchronized(buffer) {
        if (buffer.isEmpty()) "기록 없음" else buffer.joinToString("\n")
    }
}
