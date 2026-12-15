package com.example.ui.screens.chat

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.activity.result.IntentSenderRequest
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PermMedia
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ScannedPdfDraft(
    val pdfFile: File,
    val defaultFileName: String,
    val pageCount: Int,
    val fileSizeBytes: Long,
    val previewImageFile: File?
)

internal fun Context.findHostActivity(): Activity? {
    var current: Context? = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}

/**
 * Launches Google Play Services' native ML Kit Document Scanner (the exact built-in Google Drive
 * document scanner with auto edge detection, perspective crop, shadow/stain cleaning, filters,
 * gallery import, and multi-page PDF export).
 */
internal fun launchNativeGoogleDocumentScanner(
    context: Context,
    onIntentSenderReady: (IntentSenderRequest) -> Unit,
    onError: (String) -> Unit
) {
    val activity = context.findHostActivity()
    if (activity == null) {
        onError("Unable to start document scanner from this screen.")
        return
    }
    try {
        val options = GmsDocumentScannerOptions.Builder()
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .setResultFormats(
                GmsDocumentScannerOptions.RESULT_FORMAT_PDF,
                GmsDocumentScannerOptions.RESULT_FORMAT_JPEG
            )
            .setGalleryImportAllowed(true)
            .setPageLimit(24)
            .build()
        val scanner = GmsDocumentScanning.getClient(options)
        scanner.getStartScanIntent(activity)
            .addOnSuccessListener { intentSender ->
                onIntentSenderReady(IntentSenderRequest.Builder(intentSender).build())
            }
            .addOnFailureListener { err ->
                onError(err.localizedMessage ?: "Google Document Scanner is unavailable on this device.")
            }
    } catch (e: Exception) {
        onError(e.localizedMessage ?: "Failed to launch Google Document Scanner.")
    }
}

/**
 * Copies the transient PDF (and first-page thumbnail JPEG) returned by Google Play Services'
 * Document Scanner into our app cache immediately so it remains readable for review and upload.
 */
internal fun extractScannedPdfDraft(context: Context, resultData: Intent?): ScannedPdfDraft? {
    val scanResult = GmsDocumentScanningResult.fromActivityResultIntent(resultData) ?: return null
    val pdf = scanResult.pdf ?: return null
    val scansDir = File(context.cacheDir, "scanned_docs").apply { mkdirs() }
    val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
    val defaultName = "Scan_$stamp.pdf"
    val outPdfFile = File(scansDir, defaultName)

    context.contentResolver.openInputStream(pdf.uri)?.use { input ->
        FileOutputStream(outPdfFile).use { output ->
            input.copyTo(output)
        }
    } ?: return null

    if (!outPdfFile.exists() || outPdfFile.length() <= 0L) return null

    var previewFile: File? = null
    val firstPageUri = scanResult.pages?.firstOrNull()?.imageUri
    if (firstPageUri != null) {
        try {
            val thumb = File(scansDir, "thumb_$stamp.jpg")
            context.contentResolver.openInputStream(firstPageUri)?.use { input ->
                FileOutputStream(thumb).use { output ->
                    input.copyTo(output)
                }
            }
            if (thumb.exists() && thumb.length() > 0L) {
                previewFile = thumb
            }
        } catch (_: Exception) {
            previewFile = null
        }
    }

    val pageCount = pdf.pageCount.coerceAtLeast(scanResult.pages?.size ?: 1)
    return ScannedPdfDraft(
        pdfFile = outPdfFile,
        defaultFileName = defaultName,
        pageCount = pageCount,
        fileSizeBytes = outPdfFile.length(),
        previewImageFile = previewFile
    )
}

internal fun sanitizeScannedPdfFileName(rawName: String, fallback: String): String {
    val trimmed = rawName.trim()
        .replace(Regex("[\\\\/:*?\"<>|]"), "_")
        .replace(Regex("\\s+"), " ")
        .trim('.')
    if (trimmed.isBlank()) {
        return if (fallback.endsWith(".pdf", ignoreCase = true)) fallback else "$fallback.pdf"
    }
    return if (trimmed.endsWith(".pdf", ignoreCase = true)) trimmed else "$trimmed.pdf"
}

private fun formatPdfSizeLabel(bytes: Long): String {
    return when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
        else -> String.format(Locale.US, "%.2f MB", bytes / (1024.0 * 1024.0))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WhatsAppDocumentPickerSheet(
    onDismiss: () -> Unit,
    onScanDocumentClick: () -> Unit,
    onBrowseFilesClick: () -> Unit,
    onGalleryAsDocumentClick: () -> Unit
) {
    val isDark = com.example.ui.theme.LocalIsDarkTheme.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val sheetBg = if (isDark) Color(0xFF1A252C) else Color.White
    val primaryText = if (isDark) Color(0xFFE9EDEF) else Color(0xFF111B21)
    val secondaryText = if (isDark) Color(0xFF8696A0) else Color(0xFF54656F)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = sheetBg,
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
                .padding(bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "Send Document",
                        fontSize = 19.sp,
                        fontWeight = FontWeight.Bold,
                        color = primaryText
                    )
                    Text(
                        text = "Scan with Google Drive Scanner or pick any file",
                        fontSize = 12.5.sp,
                        color = secondaryText
                    )
                }
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("close_document_picker_sheet")
                ) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Close document options",
                        tint = secondaryText
                    )
                }
            }

            Spacer(modifier = Modifier.height(2.dp))

            // Primary featured option: Native Google Drive Document Scanner
            DocumentPickerOptionRow(
                icon = Icons.Default.DocumentScanner,
                title = "Scan Document",
                subtitle = "Auto-crop, clean shadows, filters & multi-page PDF",
                badgeText = "Google Scanner",
                gradientColors = listOf(Color(0xFF00A884), Color(0xFF008069)),
                featured = true,
                isDark = isDark,
                testTag = "scan_document_google_option",
                onClick = {
                    onDismiss()
                    onScanDocumentClick()
                }
            )

            // Secondary option: System Document Browser
            DocumentPickerOptionRow(
                icon = Icons.Default.FolderOpen,
                title = "Browse Files",
                subtitle = "PDF, Word, Excel, ZIP, APKs & other documents",
                badgeText = null,
                gradientColors = listOf(Color(0xFF7F66FF), Color(0xFF5151C6)),
                featured = false,
                isDark = isDark,
                testTag = "browse_files_option",
                onClick = {
                    onDismiss()
                    onBrowseFilesClick()
                }
            )

            // Third option: Uncompressed gallery media as document (WhatsApp parity)
            DocumentPickerOptionRow(
                icon = Icons.Default.PermMedia,
                title = "Choose from Gallery",
                subtitle = "Send original uncompressed photos & videos as files",
                badgeText = "HD File",
                gradientColors = listOf(Color(0xFF00B4D8), Color(0xFF0077B6)),
                featured = false,
                isDark = isDark,
                testTag = "gallery_as_document_option",
                onClick = {
                    onDismiss()
                    onGalleryAsDocumentClick()
                }
            )
        }
    }
}

@Composable
private fun DocumentPickerOptionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    badgeText: String?,
    gradientColors: List<Color>,
    featured: Boolean,
    isDark: Boolean,
    testTag: String,
    onClick: () -> Unit
) {
    val cardBg = when {
        featured && isDark -> Color(0xFF00A884).copy(alpha = 0.14f)
        featured -> Color(0xFF00A884).copy(alpha = 0.08f)
        isDark -> Color(0xFF233138)
        else -> Color(0xFFF6F8FA)
    }
    val borderColor = when {
        featured -> Color(0xFF00A884).copy(alpha = if (isDark) 0.45f else 0.32f)
        isDark -> Color.White.copy(alpha = 0.07f)
        else -> Color(0xFFE2E8F0)
    }
    val titleColor = if (isDark) Color(0xFFE9EDEF) else Color(0xFF111B21)
    val subtitleColor = if (isDark) Color(0xFF9EB0BA) else Color(0xFF54656F)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
            .clip(RoundedCornerShape(18.dp))
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = cardBg,
        border = BorderStroke(1.dp, borderColor)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(48.dp)
                    .clip(CircleShape)
                    .background(Brush.verticalGradient(gradientColors)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = title,
                    tint = Color.White,
                    modifier = Modifier.size(24.dp)
                )
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = title,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = titleColor,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (!badgeText.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = if (featured) Color(0xFF00A884).copy(alpha = 0.2f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.14f)
                        ) {
                            Text(
                                text = badgeText,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (featured) Color(0xFF00A884) else MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
                            )
                        }
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    fontSize = 12.5.sp,
                    color = subtitleColor,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
fun ScannedDocumentReviewDialog(
    draft: ScannedPdfDraft,
    onSend: (finalFileName: String) -> Unit,
    onRescan: () -> Unit,
    onDismiss: () -> Unit
) {
    val isDark = com.example.ui.theme.LocalIsDarkTheme.current
    val baseDefault = remember(draft.defaultFileName) {
        draft.defaultFileName.removeSuffix(".pdf")
    }
    var fileNameInput by remember(draft.defaultFileName) { mutableStateOf(baseDefault) }
    val surfaceColor = if (isDark) Color(0xFF1A252C) else Color.White
    val primaryText = if (isDark) Color(0xFFE9EDEF) else Color(0xFF111B21)
    val secondaryText = if (isDark) Color(0xFF9EB0BA) else Color(0xFF54656F)
    val pageLabel = if (draft.pageCount == 1) "1 page" else "${draft.pageCount} pages"

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp),
            shape = RoundedCornerShape(24.dp),
            color = surfaceColor,
            tonalElevation = 8.dp,
            shadowElevation = 16.dp
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(Color(0xFFEF4444).copy(alpha = 0.14f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.PictureAsPdf,
                                contentDescription = "Scanned PDF",
                                tint = Color(0xFFEF4444),
                                modifier = Modifier.size(21.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = "Scanned PDF Ready",
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                color = primaryText
                            )
                            Text(
                                text = "$pageLabel • ${formatPdfSizeLabel(draft.fileSizeBytes)} • PDF",
                                fontSize = 12.sp,
                                color = secondaryText
                            )
                        }
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Cancel scanned PDF",
                            tint = secondaryText
                        )
                    }
                }

                // Scanned first-page preview card
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp, max = 230.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(if (isDark) Color(0xFF111B21) else Color(0xFFF1F5F9)),
                    contentAlignment = Alignment.Center
                ) {
                    if (draft.previewImageFile != null && draft.previewImageFile.exists()) {
                        AsyncImage(
                            model = draft.previewImageFile,
                            contentDescription = "Scanned document preview",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 160.dp, max = 230.dp)
                                .padding(8.dp)
                        )
                    } else {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                            modifier = Modifier.padding(24.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Description,
                                contentDescription = "PDF preview",
                                tint = Color(0xFF00A884),
                                modifier = Modifier.size(48.dp)
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "$pageLabel scanned",
                                fontSize = 13.sp,
                                color = secondaryText
                            )
                        }
                    }

                    // Page count overlay pill
                    Surface(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(10.dp),
                        shape = RoundedCornerShape(10.dp),
                        color = Color.Black.copy(alpha = 0.68f)
                    ) {
                        Text(
                            text = pageLabel,
                            color = Color.White,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 4.dp)
                        )
                    }
                }

                OutlinedTextField(
                    value = fileNameInput,
                    onValueChange = { fileNameInput = it },
                    label = { Text("Document name") },
                    suffix = { Text(".pdf", color = secondaryText) },
                    singleLine = true,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("scanned_pdf_name_input")
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onRescan,
                        shape = RoundedCornerShape(14.dp),
                        modifier = Modifier
                            .weight(1f)
                            .height(48.dp)
                            .testTag("rescan_document_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Rescan")
                    }
                    Button(
                        onClick = {
                            val cleanName = sanitizeScannedPdfFileName(fileNameInput, draft.defaultFileName)
                            onSend(cleanName)
                        },
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00A884)),
                        modifier = Modifier
                            .weight(1.35f)
                            .height(48.dp)
                            .testTag("send_scanned_pdf_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.Send,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Send PDF", fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}
