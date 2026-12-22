package com.immichpicker.app.ui.util

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

object FormatUtils {

    fun formatDuration(durationMs: Long): String {
        if (durationMs <= 0L) return "0:00"
        val totalSeconds = durationMs / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return if (hours > 0L) {
            String.format(Locale.US, "%d:%02d:%02d", hours, minutes, seconds)
        } else {
            String.format(Locale.US, "%d:%02d", minutes, seconds)
        }
    }

    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return "Unknown size"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    fun formatFullDateTime(timestampMs: Long): String {
        if (timestampMs <= 0L) return "Unknown date"
        val fmt = SimpleDateFormat("EEE, MMM d, yyyy • h:mm a", Locale.getDefault())
        return fmt.format(Date(timestampMs))
    }

    fun dateSectionHeader(timestampMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        if (timestampMs <= 0L) return "Undated"
        val nowCal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val itemCal = Calendar.getInstance().apply { timeInMillis = timestampMs }

        val sameYear = nowCal.get(Calendar.YEAR) == itemCal.get(Calendar.YEAR)
        val dayDiff = nowCal.get(Calendar.DAY_OF_YEAR) - itemCal.get(Calendar.DAY_OF_YEAR)

        return when {
            sameYear && dayDiff == 0 -> "Today"
            sameYear && dayDiff == 1 -> "Yesterday"
            sameYear && dayDiff in 2..6 -> SimpleDateFormat("EEEE", Locale.getDefault()).format(Date(timestampMs))
            sameYear -> SimpleDateFormat("MMMM yyyy", Locale.getDefault()).format(Date(timestampMs))
            else -> SimpleDateFormat("MMMM yyyy", Locale.getDefault()).format(Date(timestampMs))
        }
    }
}
