/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.ui.dialog

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aurora.store.util.HostsCheckResult

@Composable
fun HostsCheckDialog(
    result: HostsCheckResult,
    isManualCheck: Boolean,
    isFixing: Boolean = false,
    statusMessage: String? = null,
    onFixWithRoot: () -> Unit,
    onRecheck: () -> Unit,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val hasBlocks = result.blockedEntries.isNotEmpty()
    val requiredCount = result.blockedEntries.count { it.required }

    val title = when {
        !result.readable -> "שגיאה בבדיקת קובץ hosts"
        !hasBlocks -> "קובץ hosts תקין"
        requiredCount > 0 -> "נמצאו חסימות בקובץ hosts"
        else -> "נמצאו חסימות אופציונליות"
    }

    AlertDialog(
        onDismissRequest = { if (!isFixing) onDismiss() },
        title = {
            Text(text = title)
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 360.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                if (!result.readable) {
                    Text(
                        text = result.errorMessage ?: "לא ניתן היה לקרוא את קובץ ה-hosts במכשיר.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                } else if (!hasBlocks) {
                    Text(
                        text = "לא נמצאו כתובות שחוסמות את Aurora Store מתוך ${result.checkedDomainsCount} כתובות שנבדקו (GitHub, רשימה לבנה, Google Play ועוד).",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    result.hostsFilePath?.let { path ->
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = "נתיב שנבדק: $path${if (result.isSystemlessHosts) " (Magisk Systemless)" else ""}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                } else {
                    Text(
                        text = "נמצאו ${result.blockedEntries.size} כתובות חסומות בקובץ ה-hosts שעלולות לשבש חלק מהתכונות של Aurora Store (כגון רשימה לבנה, עדכונים או הורדת אפליקציות).",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    result.hostsFilePath?.let { path ->
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "קובץ: $path${if (result.isSystemlessHosts) " (Magisk Systemless)" else ""}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))

                    result.blockedEntries.forEachIndexed { index, entry ->
                        if (index > 0) {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (entry.required) {
                                MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                            } else {
                                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(modifier = Modifier.padding(10.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = entry.host,
                                        style = MaterialTheme.typography.bodyMedium.copy(
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.SemiBold
                                        ),
                                        modifier = Modifier.weight(1f)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = if (entry.required) "חובה" else "אופציונלי",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (entry.required) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = entry.description,
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Text(
                                    text = "שורה ${entry.lineNumber}: ${entry.ip} ${entry.host}",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = FontFamily.Monospace
                                    ),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    if (!result.hasRoot) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "לא זוהתה גישת Root — ניתן להעתיק את הרשימה ולהסיר את השורות האלו ידנית מקובץ ה-hosts (או להשתמש במודול Systemless Hosts).",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                if (!statusMessage.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = statusMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (hasBlocks && result.hasRoot) {
                    Button(
                        onClick = onFixWithRoot,
                        enabled = !isFixing,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (isFixing) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(text = "מסיר חסימות...")
                        } else {
                            Text(text = "הסר חסימות אוטומטית (Root)")
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                }
                if (hasBlocks) {
                    OutlinedButton(
                        onClick = {
                            val textToCopy = result.blockedEntries.joinToString("\n") {
                                "${it.ip} ${it.host} # ${it.description}"
                            }
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            clipboard?.setPrimaryClip(ClipData.newPlainText("Aurora blocked hosts", textToCopy))
                            Toast.makeText(context, "רשימת הכתובות החסומות הועתקה", Toast.LENGTH_SHORT).show()
                        },
                        enabled = !isFixing,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(text = "העתק רשימת חסימות")
                    }
                }
                if (isManualCheck) {
                    if (hasBlocks) {
                        Spacer(modifier = Modifier.height(6.dp))
                    }
                    OutlinedButton(
                        onClick = onRecheck,
                        enabled = !isFixing,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(text = "בדוק שוב")
                    }
                }
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !isFixing
            ) {
                Text(text = if (isManualCheck || !hasBlocks) "סגור" else "התעלם מהתראה זו")
            }
        }
    )
}
