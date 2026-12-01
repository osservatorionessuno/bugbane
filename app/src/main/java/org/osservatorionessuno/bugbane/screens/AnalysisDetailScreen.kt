package org.osservatorionessuno.bugbane.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.DateFormat
import java.time.Instant
import java.util.Date
import org.osservatorionessuno.bugbane.R
import org.osservatorionessuno.libmvt.common.AlertLevel

@Composable
fun ScanDetailScreen(
    acquisitionDir: File,
    scanFile: File,
    modifier: Modifier = Modifier
) {
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    val uriHandler = LocalUriHandler.current
    val supportUrl = stringResource(R.string.spyware_support_url)
    var acquisitionMeta by remember { mutableStateOf<JSONObject?>(null) }
    var scanMeta by remember { mutableStateOf<JSONObject?>(null) }
    var results by remember { mutableStateOf(listOf<GroupedScanResult>()) }

    LaunchedEffect(acquisitionDir, scanFile) {
        val metaFile = File(acquisitionDir, "acquisition.json")
        if (metaFile.exists()) {
            try { acquisitionMeta = JSONObject(metaFile.readText()) } catch (_: Throwable) {}
        }
        try {
            val obj = JSONObject(scanFile.readText())
            scanMeta = obj
            val arr = obj.optJSONArray("groupedResults") ?: JSONArray()
            results = parseGroupedArray(arr)
        } catch (_: Exception) {
        }
    }

    val hasCritical = results.any {
        try {
            AlertLevel.valueOf(it.level.uppercase()) == AlertLevel.CRITICAL
        } catch (_: IllegalArgumentException) {
            false
        }
    }
    val shown = results
        .filter {
            try {
                AlertLevel.valueOf(it.level.uppercase()) != AlertLevel.LOG
            } catch (_: IllegalArgumentException) {
                true // Keep unknown levels
            }
        }
        .sortedBy {
            try {
                AlertLevel.valueOf(it.level.uppercase()).level
            } catch (_: IllegalArgumentException) {
                Int.MAX_VALUE // Put unknown levels at the end
            }
        }
    fun completedText(meta: JSONObject?) = meta?.optString("completed")?.let { s ->
        try { dateFormat.format(Date.from(Instant.parse(s))) } catch (_: Exception) { s }
    }
    val acquisitionCompleted = completedText(acquisitionMeta)
    val analysisCompleted = completedText(scanMeta)
    val context = LocalContext.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                acquisitionCompleted?.let {
                    Text(
                        stringResource(R.string.analysis_details_acquisition_completed, it),
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
                analysisCompleted?.let {
                    Text(
                        stringResource(R.string.analysis_details_analysis_completed, it),
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
            }
            // The system share sheet also offers "Copy", so one button covers both.
            IconButton(onClick = {
                val header = listOfNotNull(
                    context.getString(R.string.app_name),
                    acquisitionCompleted?.let { context.getString(R.string.analysis_details_acquisition_completed, it) },
                    analysisCompleted?.let { context.getString(R.string.analysis_details_analysis_completed, it) },
                ).joinToString("\n")
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, header + "\n\n" + resultsReport(shown))
                }
                context.startActivity(Intent.createChooser(intent, null))
            }) {
                Icon(Icons.Default.Share, contentDescription = stringResource(R.string.analysis_details_share))
            }
        }

        if (hasCritical) {
            Card(
                modifier = Modifier
                    .fillMaxWidth(),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    Text(
                        text = stringResource(R.string.analysis_spyware_warning_title),
                        style = MaterialTheme.typography.bodyMedium
                    )

                    Spacer(modifier = Modifier.height(12.dp))

                    Button(
                        onClick = {
                            uriHandler.openUri(supportUrl)
                        }
                    ) {
                        Text(stringResource(R.string.analysis_spyware_warning_button))
                    }
                }
            }
        }

        HorizontalDivider()

        GroupedResultList(
            results = shown,
            modifier = Modifier.weight(1f)
        )
    }
}

data class GroupedScanResult(
    val id: String,
    val level: String,
    val title: String,
    val context: String,
    val detections: List<DetectionEntry>,
)

data class DetectionEntry(
    val value: List<String>,
)

/** Plain-text rendering of the result cards, one block per result, for sharing. */
fun resultsReport(results: List<GroupedScanResult>): String =
    if (results.isEmpty()) "No detections" else results.joinToString("\n\n") { r ->
        val count = if (r.detections.size > 1) " (${r.detections.size})" else ""
        val lines = mutableListOf("${r.level.uppercase()}: ${r.title}$count")
        if (r.context.isNotEmpty()) lines += "  ${r.context}"
        for (d in r.detections) if (d.value.isNotEmpty()) lines += "  - ${d.value.joinToString(", ")}"
        lines.joinToString("\n")
    }

private fun parseGroupedArray(arr: JSONArray): List<GroupedScanResult> = buildList {
    for (i in 0 until arr.length()) {
        val o = arr.getJSONObject(i)
        val detectionsArr = o.optJSONArray("detections")
        val detections = buildList {
            if (detectionsArr != null) {
                for (j in 0 until detectionsArr.length()) {
                    val entry = detectionsArr.getJSONObject(j)
                    val valueArr = entry.optJSONArray("value")
                    val values = buildList {
                        if (valueArr != null) {
                            for (k in 0 until valueArr.length()) {
                                add(valueArr.optString(k))
                            }
                        }
                    }
                    add(DetectionEntry(values))
                }
            }
        }
        add(
            GroupedScanResult(
                id = o.optString("id"),
                level = o.optString("level"),
                title = o.optString("title"),
                context = o.optString("context"),
                detections = detections,
            ),
        )
    }
}

@Composable
private fun GroupedResultList(
    results: List<GroupedScanResult>,
    modifier: Modifier = Modifier
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        contentPadding = PaddingValues(8.dp)
    ) {
        items(results) { result ->
            ExpandableGroupedResultItem(result = result)
        }
    }
}

@Composable
private fun ExpandableGroupedResultItem(result: GroupedScanResult) {
    var expanded by remember { mutableStateOf(false) }
    val titleText = if (result.detections.size > 1) {
        "${result.title} (${result.detections.size})"
    } else {
        result.title
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { expanded = !expanded },
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer
        ),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val alertLevel = try {
                        AlertLevel.valueOf(result.level.uppercase())
                    } catch (_: IllegalArgumentException) {
                        AlertLevel.INFO
                    }
                    Icon(
                        imageVector = alertLevel.icon,
                        contentDescription = result.level,
                        tint = alertLevel.getColor(),
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        text = result.level,
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp
                        ),
                        color = alertLevel.getColor()
                    )
                }
                Column(
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        text = titleText,
                        style = MaterialTheme.typography.bodyLarge
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (expanded) "Collapse" else "Expand",
                    modifier = Modifier.size(24.dp)
                )
            }

            AnimatedVisibility(
                visible = expanded,
                enter = fadeIn() + expandVertically(),
                exit = fadeOut() + shrinkVertically()
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HorizontalDivider(modifier = Modifier.padding(bottom = 4.dp))
                    if (result.context.isNotEmpty()) {
                        Text(
                            text = result.context,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    for (entry in result.detections) {
                        if (entry.value.isEmpty()) continue
                        Text(
                            text = "• ${entry.value.joinToString(", ")}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private val AlertLevel.icon: ImageVector
    get() = when (this) {
        AlertLevel.CRITICAL -> Icons.Default.Error
        AlertLevel.HIGH -> Icons.Default.Warning
        AlertLevel.MEDIUM -> Icons.Default.Info
        AlertLevel.LOW -> Icons.Default.Info
        AlertLevel.INFO -> Icons.Default.Info
        AlertLevel.LOG -> Icons.Default.Description
    }

@Composable
private fun AlertLevel.getColor(): Color {
    return when (this) {
        AlertLevel.CRITICAL -> MaterialTheme.colorScheme.error
        AlertLevel.HIGH -> MaterialTheme.colorScheme.error.copy(alpha = 0.8f)
        AlertLevel.MEDIUM -> MaterialTheme.colorScheme.secondary
        AlertLevel.LOW -> MaterialTheme.colorScheme.primary
        AlertLevel.INFO -> MaterialTheme.colorScheme.onSurfaceVariant
        AlertLevel.LOG -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}
