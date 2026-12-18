package com.example.ui.screens.settings

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.repository.FirebaseManager
import com.example.ui.components.TacticalStatusPill
import com.example.ui.components.surfaceFinishOverlay
import com.example.ui.theme.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.graphics.vector.ImageVector
import kotlinx.coroutines.launch

import android.media.RingtoneManager
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.data.model.BlockedContactInfo
import com.example.util.ContactsHelper
import com.example.util.LksRingtoneManager
import com.example.util.GitHubUpdater
import com.example.util.UpdateInfo
import com.example.ui.components.UpdateDialog

enum class SettingsCategory(
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val accent: Color
) {
    ALL("All Categories", "Complete overview", Icons.Default.GridView, SignalAmber),
    APPEARANCE("Liquid & Fog Glass", "iPhone Liquid Glass, Fog & 3D Clay", Icons.Default.AutoAwesome, Color(0xFF38BDF8)),
    CALLS_AUDIO("Calls & Swipe UI", "iPhone/Samsung Swipe, Ringtone & WebRTC", Icons.Default.RingVolume, CyberMint),
    PRIVACY("Privacy & DND", "Do Not Disturb, Blocking & E2EE", Icons.Default.Shield, CrimsonAlert),
    BATTERY_OEM("24/7 Readiness", "Battery Saver & OEM Autostart", Icons.Default.BatteryChargingFull, SignalAmber),
    STORAGE_WEB("Storage & Web", "Linked Devices QR & Chat Storage", Icons.Default.QrCodeScanner, TelemetryBlue),
    SYSTEM("System & Updates", "Live Logs, Updates & Creator", Icons.Default.SystemUpdate, Color(0xFFE879F9))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    firebaseManager: FirebaseManager,
    initialCategory: SettingsCategory = SettingsCategory.ALL,
    onBackClick: (() -> Unit)? = null,
    onNavigateToStorage: () -> Unit = {},
    onNavigateToLinkedDevices: () -> Unit = {}
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val themeManager = remember { ThemeManager.getInstance(context) }
    val currentThemeColor = LocalThemeColor.current
    val surfaceStyle = LocalSurfaceStyle.current
    val isDarkModeGlobal by themeManager.isDarkMode.collectAsState()
    val incomingCallStyle by themeManager.incomingCallStyle.collectAsState()
    val incomingSwipeDirection by themeManager.incomingSwipeDirection.collectAsState()
    var selectedCategory by remember(initialCategory) { mutableStateOf(initialCategory) }
    var searchQuery by remember { mutableStateOf("") }

    val wallpaperManager = remember { com.example.util.ChatWallpaperManager.getInstance(context) }
    val wallpaperConfig by wallpaperManager.config.collectAsState()
    val chatRepository = remember { com.example.data.repository.ChatRepository.getInstance(context) }
    var storageSummary by remember { mutableStateOf<com.example.data.local.StorageUsageSummary?>(null) }
    var overlay by remember { mutableStateOf<SettingsOverlay>(SettingsOverlay.None) }

    LaunchedEffect(Unit) {
        try {
            storageSummary = chatRepository.getStorageUsageSummary()
        } catch (_: Exception) {}
    }

    val wallpaperPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) {
            val success = wallpaperManager.setCustomPhoto(uri)
            if (success) {
                Toast.makeText(context, "Chat wallpaper updated!", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(context, "Failed to load photo", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val isDndEnabled by firebaseManager.isDndEnabled.collectAsState()
    val blockedNumbers by firebaseManager.blockedNumbers.collectAsState()
    val registeredUsers by firebaseManager.registeredUsers.collectAsState()
    val syncedContacts by firebaseManager.syncedContacts.collectAsState()
    val callLogs by firebaseManager.callLogs.collectAsState()

    val dialerPrefs = remember { context.getSharedPreferences("dialer_prefs", android.content.Context.MODE_PRIVATE) }
    var isNoiseSuppressionOn by remember { mutableStateOf(true) }
    var isEchoCancellationOn by remember { mutableStateOf(true) }
    var isDataSaverOn by remember { mutableStateOf(dialerPrefs.getBoolean("low_data_mode", false)) }
    var isVibrateOn by remember { mutableStateOf(true) }
    val gitHubUpdater = remember { GitHubUpdater(context) }
    var isCheckingForUpdate by remember { mutableStateOf(false) }
    val updateDownloadState by gitHubUpdater.downloadState.collectAsState()
    var isShakeEnabled by remember { mutableStateOf(dialerPrefs.getBoolean("shake_to_report_enabled", true)) }

    val powerManager = remember { context.getSystemService(android.content.Context.POWER_SERVICE) as? android.os.PowerManager }
    var isIgnoringBattery by remember {
        mutableStateOf(
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
            } else true
        )
    }

    // Ringtone & Caller Tune (Hello Tune) States
    var appRingtoneState by remember { mutableStateOf(LksRingtoneManager.getAppRingtone(context)) }
    var callerTuneState by remember { mutableStateOf(com.example.util.LksCallerTuneManager.getMyCallerTune(context)) }
    var audioPreviewState by remember { mutableStateOf(SettingsAudioPreviewState.IDLE) }
    val isPreviewPlaying = audioPreviewState == SettingsAudioPreviewState.RINGTONE_PLAYING
    val isCallerTunePreviewPlaying = audioPreviewState == SettingsAudioPreviewState.CALLER_TUNE_PLAYING
    val isCallerTuneLoading = audioPreviewState == SettingsAudioPreviewState.CALLER_TUNE_LOADING

    LaunchedEffect(Unit) {
        val currentLocalTune = com.example.util.LksCallerTuneManager.getMyCallerTune(context)
        if (currentLocalTune.isConfigured && currentLocalTune != callerTuneState) {
            callerTuneState = currentLocalTune
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            LksRingtoneManager.stopPreview()
            com.example.util.LksCallerTuneManager.stopPreview()
            audioPreviewState = SettingsAudioPreviewState.IDLE
        }
    }

    // System Ringtone Picker Launcher
    val systemRingtoneLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == android.app.Activity.RESULT_OK) {
            val pickedUri = result.data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            if (pickedUri != null) {
                LksRingtoneManager.setAppRingtone(context, pickedUri)
                appRingtoneState = LksRingtoneManager.getAppRingtone(context)
                Toast.makeText(context, "Ringtone set: ${appRingtoneState.second}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    val audioFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { pickedUri ->
        if (pickedUri != null) {
            overlay = SettingsOverlay.SongTrimmer(
                uri = pickedUri,
                title = LksRingtoneManager.getRingtoneTitle(context, pickedUri)
            )
        }
    }

    when (val activeOverlay = overlay) {
        SettingsOverlay.None -> Unit
        SettingsOverlay.DeveloperProfile -> {
            DeveloperProfileDialog(onDismiss = { overlay = SettingsOverlay.None })
        }
        SettingsOverlay.BlockNumber -> {
            BlockNumberPickerModal(
                firebaseManager = firebaseManager,
                onDismiss = { overlay = SettingsOverlay.None }
            )
        }
        SettingsOverlay.Diagnostics -> {
            com.example.ui.components.ShakeReportDialog(
                triggerType = "MANUAL_SETTINGS",
                onDismiss = { overlay = SettingsOverlay.None }
            )
        }
        SettingsOverlay.LiveLogs -> {
            com.example.ui.components.LiveLogViewerDialog(
                onDismiss = { overlay = SettingsOverlay.None }
            )
        }
        is SettingsOverlay.UpdateAvailable -> {
            val info = activeOverlay.info
            UpdateDialog(
                updateInfo = info,
                downloadState = updateDownloadState,
                onDownloadClick = {
                    gitHubUpdater.downloadUpdate(info.downloadUrl, info.latestVersion)
                },
                onInstallClick = { uri ->
                    gitHubUpdater.installApk(uri)
                },
                onDismissRequest = {
                    gitHubUpdater.dismissUpdate(info.latestVersion)
                    overlay = SettingsOverlay.None
                }
            )
        }
        is SettingsOverlay.SongTrimmer -> {
            com.example.ui.components.SongTrimmerDialog(
                uri = activeOverlay.uri,
                songTitle = activeOverlay.title,
                onSave = { trimmedUri ->
                    LksRingtoneManager.setAppRingtone(context, trimmedUri)
                    appRingtoneState = LksRingtoneManager.getAppRingtone(context)
                    Toast.makeText(context, "Ringtone set: ${appRingtoneState.second}", Toast.LENGTH_SHORT).show()
                    overlay = SettingsOverlay.None
                },
                onDismiss = { overlay = SettingsOverlay.None }
            )
        }
        SettingsOverlay.CallerTunePicker -> {
            com.example.ui.components.CallerTunePickerDialog(
                onTuneSelected = { selectedTune ->
                    callerTuneState = selectedTune
                    overlay = SettingsOverlay.None
                },
                onDismiss = { overlay = SettingsOverlay.None }
            )
        }
        SettingsOverlay.ClearMediaConfirm -> {
            AlertDialog(
                onDismissRequest = { overlay = SettingsOverlay.None },
                icon = { Icon(Icons.Default.CleaningServices, contentDescription = null, tint = TealPrimary) },
                title = { Text("Delete All Media Across All Chats?") },
                text = { Text("This will permanently delete all downloaded videos, photos, and audio notes from your phone to free up space. Text chat messages will be kept.") },
                confirmButton = {
                    Button(
                        onClick = {
                            overlay = SettingsOverlay.None
                            coroutineScope.launch {
                                val freed = chatRepository.clearAllChatMedia()
                                storageSummary = chatRepository.getStorageUsageSummary()
                                val mb = freed / (1024.0 * 1024.0)
                                val sizeStr = if (mb >= 1.0) String.format("%.1f MB", mb) else "${freed / 1024} KB"
                                Toast.makeText(context, "All media cleared! Freed $sizeStr", Toast.LENGTH_SHORT).show()
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = TealPrimary)
                    ) {
                        Text("Delete Media")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { overlay = SettingsOverlay.None }) {
                        Text("Cancel")
                    }
                }
            )
        }
        SettingsOverlay.ClearAllConfirm -> {
            AlertDialog(
                onDismissRequest = { overlay = SettingsOverlay.None },
                icon = { Icon(Icons.Default.DeleteForever, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
                title = { Text("Clear All Chats?") },
                text = { Text("This will permanently delete ALL messages, conversations, and media files from this device.") },
                confirmButton = {
                    Button(
                        onClick = {
                            overlay = SettingsOverlay.None
                            coroutineScope.launch {
                                chatRepository.clearAllChats()
                                storageSummary = chatRepository.getStorageUsageSummary()
                                Toast.makeText(context, "All chats cleared", Toast.LENGTH_SHORT).show()
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    ) {
                        Text("Clear Everything", fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { overlay = SettingsOverlay.None }) {
                        Text("Cancel")
                    }
                }
            )
        }
    }

    Scaffold(
        containerColor = HudBackgroundPrimary,
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "SETTINGS HUB",
                            fontFamily = SpaceGroteskFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 18.sp,
                            color = HudTextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        TacticalStatusPill(
                            text = surfaceStyle.badge,
                            dotColor = CyberMint
                        )
                    }
                },
                navigationIcon = {
                    if (onBackClick != null) {
                        IconButton(
                            onClick = onBackClick,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = HudTextPrimary)
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = HudBackgroundPrimary
                )
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(HudBackgroundPrimary)
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp)
        ) {
            // ── 0. Instant Settings Search & Quick Filter Bar ─────────────────────
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { query ->
                    searchQuery = query
                    val q = query.trim().lowercase()
                    if (q.isNotEmpty()) {
                        selectedCategory = when {
                            q.contains("swipe") || q.contains("pickup") || q.contains("answer") ||
                                q.contains("ringtone") || q.contains("tune") || q.contains("audio") ||
                                q.contains("samsung") || q.contains("call") -> SettingsCategory.CALLS_AUDIO
                            q.contains("liquid") || q.contains("fog") || q.contains("frosted") ||
                                q.contains("glass") || q.contains("clay") || q.contains("dark") ||
                                q.contains("light") || q.contains("theme") || q.contains("iphone") ||
                                q.contains("wallpaper") -> SettingsCategory.APPEARANCE
                            q.contains("dnd") || q.contains("block") || q.contains("spam") ||
                                q.contains("privacy") -> SettingsCategory.PRIVACY
                            q.contains("battery") || q.contains("oem") || q.contains("background") -> SettingsCategory.BATTERY_OEM
                            q.contains("storage") || q.contains("qr") || q.contains("web") ||
                                q.contains("linked") -> SettingsCategory.STORAGE_WEB
                            q.contains("update") || q.contains("log") || q.contains("system") -> SettingsCategory.SYSTEM
                            else -> SettingsCategory.ALL
                        }
                    }
                },
                placeholder = {
                    Text(
                        text = "Search settings (e.g., Liquid Glass, Call Swipe, Samsung, Ringtone)...",
                        fontFamily = SpaceGroteskFontFamily,
                        fontSize = 13.sp,
                        color = HudTextSecondary
                    )
                },
                leadingIcon = {
                    Icon(
                        Icons.Default.Search,
                        contentDescription = "Search Settings",
                        tint = currentThemeColor.primary
                    )
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = {
                            searchQuery = ""
                            selectedCategory = SettingsCategory.ALL
                        }) {
                            Icon(Icons.Default.Close, contentDescription = "Clear search", tint = HudTextSecondary)
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = surfaceStyle.resolvedCardColor(isDarkModeGlobal),
                    unfocusedContainerColor = surfaceStyle.resolvedCardColor(isDarkModeGlobal),
                    focusedBorderColor = currentThemeColor.primary,
                    unfocusedBorderColor = surfaceStyle.resolvedBorderColor(isDarkModeGlobal)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .surfaceFinishOverlay(surfaceStyle, 16.dp, currentThemeColor.primary)
            )

            Spacer(modifier = Modifier.height(12.dp))

            // ── 1. Horizontal Category Filter Strip ─────────────────────────────
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                SettingsCategory.entries.forEach { cat ->
                    val isSelected = selectedCategory == cat
                    Surface(
                        onClick = { selectedCategory = cat },
                        modifier = Modifier
                            .defaultMinSize(minHeight = 44.dp)
                            .surfaceFinishOverlay(surfaceStyle, 14.dp, cat.accent),
                        shape = RoundedCornerShape(14.dp),
                        color = if (isSelected) cat.accent.copy(alpha = 0.22f) else surfaceStyle.resolvedCardColor(isDarkModeGlobal),
                        border = BorderStroke(
                            if (isSelected) 1.5.dp else 1.dp,
                            if (isSelected) cat.accent else surfaceStyle.resolvedBorderColor(isDarkModeGlobal)
                        )
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = cat.icon,
                                contentDescription = cat.title,
                                tint = if (isSelected) cat.accent else HudTextSecondary,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = cat.title,
                                fontFamily = SpaceGroteskFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 12.sp,
                                color = if (isSelected) HudTextPrimary else HudTextSecondary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // ── 2. Category Quick-Jump Grid (When viewing ALL) or Back-to-All Banner ──
            if (selectedCategory == SettingsCategory.ALL) {
                SettingsSectionHeader("1. ORGANIZED CATEGORIES (TAP TO FOCUS)")
                val categoryRows = remember {
                    SettingsCategory.entries.filter { it != SettingsCategory.ALL }.chunked(2)
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    categoryRows.forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            rowItems.forEach { cat ->
                                Surface(
                                    onClick = { selectedCategory = cat },
                                    modifier = Modifier
                                        .weight(1f)
                                        .defaultMinSize(minHeight = 62.dp)
                                        .surfaceFinishOverlay(surfaceStyle, surfaceStyle.cornerRadiusDp.dp, cat.accent),
                                    shape = RoundedCornerShape(surfaceStyle.cornerRadiusDp.dp),
                                    color = surfaceStyle.cardColor,
                                    border = BorderStroke(1.dp, surfaceStyle.borderColor)
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Surface(
                                            shape = RoundedCornerShape(10.dp),
                                            color = cat.accent.copy(alpha = 0.18f),
                                            border = BorderStroke(1.dp, cat.accent.copy(alpha = 0.45f)),
                                            modifier = Modifier.size(36.dp)
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    imageVector = cat.icon,
                                                    contentDescription = cat.title,
                                                    tint = cat.accent,
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.width(10.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = cat.title,
                                                fontFamily = SpaceGroteskFontFamily,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 13.sp,
                                                color = HudTextPrimary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = cat.subtitle,
                                                fontFamily = SpaceGroteskFontFamily,
                                                fontSize = 10.sp,
                                                color = HudTextSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(22.dp))
            } else {
                Surface(
                    onClick = { selectedCategory = SettingsCategory.ALL },
                    modifier = Modifier
                        .fillMaxWidth()
                        .surfaceFinishOverlay(surfaceStyle, 14.dp, selectedCategory.accent),
                    shape = RoundedCornerShape(14.dp),
                    color = selectedCategory.accent.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, selectedCategory.accent)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            Icon(
                                imageVector = selectedCategory.icon,
                                contentDescription = null,
                                tint = selectedCategory.accent,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Category: ${selectedCategory.title}",
                                fontFamily = SpaceGroteskFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 13.sp,
                                color = HudTextPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Text(
                            text = "SHOW ALL",
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                            color = selectedCategory.accent,
                            maxLines = 1
                        )
                    }
                }
                Spacer(modifier = Modifier.height(18.dp))
            }

            // ══════════════════════════════════════════════════════════════════════
            // CATEGORY: CLAY & GLASS UI APPEARANCE
            // ══════════════════════════════════════════════════════════════════════
            if (selectedCategory == SettingsCategory.ALL || selectedCategory == SettingsCategory.APPEARANCE) {
                val isDarkMode by themeManager.isDarkMode.collectAsState()
                SettingsSectionHeader("APP DISPLAY MODE (LIGHT DEFAULT • DARK OPTIONAL)")
                Surface(
                    shape = RoundedCornerShape(surfaceStyle.cornerRadiusDp.dp),
                    color = surfaceStyle.cardColor,
                    border = BorderStroke(1.dp, surfaceStyle.borderColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .surfaceFinishOverlay(surfaceStyle, surfaceStyle.cornerRadiusDp.dp, currentThemeColor.primary)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = if (isDarkMode) Icons.Default.DarkMode else Icons.Default.LightMode,
                                contentDescription = null,
                                tint = if (isDarkMode) CyberMint else SignalAmber,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column {
                                Text(
                                    text = if (isDarkMode) "Dark Theme Active" else "Light Theme Active (Default)",
                                    fontFamily = SpaceGroteskFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 15.sp,
                                    color = HudTextPrimary
                                )
                                Text(
                                    text = "Applies across chats, menus, dialer, and settings",
                                    fontFamily = SpaceGroteskFontFamily,
                                    fontSize = 12.sp,
                                    color = HudTextSecondary
                                )
                            }
                        }
                        Switch(
                            checked = isDarkMode,
                            onCheckedChange = { enabled ->
                                themeManager.setDarkMode(enabled)
                            }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                SettingsSectionHeader("UI SURFACE FINISH (CLAY 3D • FROSTED GLASS • LIQUID GLASS)")
                Surface(
                    shape = RoundedCornerShape(surfaceStyle.cornerRadiusDp.dp),
                    color = surfaceStyle.cardColor,
                    border = BorderStroke(1.dp, surfaceStyle.borderColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .surfaceFinishOverlay(surfaceStyle, surfaceStyle.cornerRadiusDp.dp, currentThemeColor.primary)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.AutoAwesome,
                                contentDescription = null,
                                tint = SignalAmber,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "3D Clay & Glass UI Finish",
                                    fontFamily = SpaceGroteskFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 16.sp,
                                    color = HudTextPrimary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "Switch between 3D Soft Clay, Frosted Glass, Liquid Glass & Tactical HUD",
                                    fontFamily = SpaceGroteskFontFamily,
                                    fontSize = 12.sp,
                                    color = HudTextSecondary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        val styleRows = remember { AppSurfaceStyle.entries.chunked(2) }
                        styleRows.forEach { rowStyles ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                rowStyles.forEach { styleOption ->
                                    val isSelected = surfaceStyle == styleOption
                                    Surface(
                                        onClick = { themeManager.setSurfaceStyle(styleOption) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .defaultMinSize(minHeight = 64.dp)
                                            .surfaceFinishOverlay(styleOption, styleOption.cornerRadiusDp.dp, styleOption.highlightColor),
                                        shape = RoundedCornerShape(styleOption.cornerRadiusDp.dp),
                                        color = if (isSelected) styleOption.highlightColor.copy(alpha = 0.20f) else styleOption.cardColor,
                                        border = BorderStroke(
                                            if (isSelected) 1.8.dp else 1.dp,
                                            if (isSelected) styleOption.highlightColor else styleOption.borderColor
                                        )
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalArrangement = Arrangement.Center
                                        ) {
                                            Row(
                                                modifier = Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    text = styleOption.title,
                                                    fontFamily = SpaceGroteskFontFamily,
                                                    fontWeight = FontWeight.Bold,
                                                    fontSize = 13.sp,
                                                    color = HudTextPrimary,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                if (isSelected) {
                                                    Icon(
                                                        imageVector = Icons.Default.CheckCircle,
                                                        contentDescription = "Active",
                                                        tint = styleOption.highlightColor,
                                                        modifier = Modifier.size(16.dp)
                                                    )
                                                }
                                            }
                                            Spacer(modifier = Modifier.height(2.dp))
                                            Text(
                                                text = styleOption.subtitle,
                                                fontFamily = SpaceGroteskFontFamily,
                                                fontSize = 10.sp,
                                                color = HudTextSecondary,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))

                // App Theme & Appearance Section
                SettingsSectionHeader("THEME ACCENT COLOR")
                Surface(
                    shape = RoundedCornerShape(surfaceStyle.cornerRadiusDp.dp),
                    color = surfaceStyle.cardColor,
                    border = BorderStroke(1.dp, surfaceStyle.borderColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .surfaceFinishOverlay(surfaceStyle, surfaceStyle.cornerRadiusDp.dp, currentThemeColor.primary)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Palette,
                                contentDescription = null,
                                tint = currentThemeColor.primary,
                                modifier = Modifier.size(22.dp)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = "Theme Accent Color",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                                )
                                Text(
                                    text = "Choose your favorite app look & feel",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(16.dp))

                        // Horizontal scrolling list of theme swatches
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            AppThemeColor.entries.forEach { theme ->
                                val isSelected = currentThemeColor == theme
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { themeManager.setTheme(theme) }
                                        .padding(4.dp)
                                ) {
                                    Surface(
                                        shape = CircleShape,
                                        color = theme.previewColor,
                                        modifier = Modifier
                                            .size(46.dp)
                                            .border(
                                                width = if (isSelected) 3.dp else 1.dp,
                                                color = if (isSelected) Color.White else Color.Transparent,
                                                shape = CircleShape
                                            )
                                    ) {
                                        if (isSelected) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    Icons.Default.Check,
                                                    contentDescription = "Selected",
                                                    tint = Color.White,
                                                    modifier = Modifier.size(22.dp)
                                                )
                                            }
                                        }
                                    }

                                    Spacer(modifier = Modifier.height(6.dp))

                                    Text(
                                        text = theme.title.split(" ").last(),
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                        ),
                                        color = if (isSelected) theme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))

                // ── Chat Wallpaper & Theme Section ──────────────────────────────────
                SettingsSectionHeader("CHAT WALLPAPER & PRESETS")
                Surface(
                    shape = RoundedCornerShape(surfaceStyle.cornerRadiusDp.dp),
                    color = surfaceStyle.cardColor,
                    border = BorderStroke(1.dp, surfaceStyle.borderColor),
                    modifier = Modifier
                        .fillMaxWidth()
                        .surfaceFinishOverlay(surfaceStyle, surfaceStyle.cornerRadiusDp.dp, currentThemeColor.primary)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text(
                            text = "Chat Wallpaper",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                        )
                        Text(
                            text = "Customize the backdrop behind chat bubbles",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(modifier = Modifier.height(14.dp))

                        // Live Interactive Mini Preview
                        ChatWallpaperMiniPreview(
                            config = wallpaperConfig,
                            wallpaperManager = wallpaperManager
                        )

                        Spacer(modifier = Modifier.height(16.dp))

                        // Actions Row: Choose from Photos & Reset to Default
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = { wallpaperPickerLauncher.launch("image/*") },
                                colors = ButtonDefaults.buttonColors(containerColor = currentThemeColor.primary),
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(Icons.Default.AddPhotoAlternate, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Choose Photo", fontWeight = FontWeight.Bold)
                            }

                            if (wallpaperConfig.type != com.example.util.WallpaperType.DEFAULT) {
                                OutlinedButton(
                                    onClick = { wallpaperManager.resetToDefault() },
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Default.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("Reset")
                                }
                            }
                        }

                        if (wallpaperConfig.type == com.example.util.WallpaperType.CUSTOM) {
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = "Wallpaper Dimming: ${(wallpaperConfig.dimAlpha * 100).toInt()}%",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Slider(
                                value = wallpaperConfig.dimAlpha,
                                onValueChange = { wallpaperManager.setDimAlpha(it) },
                                valueRange = 0f..0.7f,
                                colors = SliderDefaults.colors(
                                    thumbColor = currentThemeColor.primary,
                                    activeTrackColor = currentThemeColor.primary
                                )
                            )
                        }

                        Spacer(modifier = Modifier.height(14.dp))
                        Text(
                            text = "Built-in Theme Presets",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                        )
                        Spacer(modifier = Modifier.height(8.dp))

                        // Horizontal scrolling list of preset themes
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            com.example.util.ChatWallpaperManager.PRESETS.forEach { preset ->
                                val isSelected = wallpaperConfig.type == com.example.util.WallpaperType.PRESET && wallpaperConfig.presetId == preset.id
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(12.dp))
                                        .clickable { wallpaperManager.setPreset(preset.id) }
                                        .padding(4.dp)
                                ) {
                                    Surface(
                                        shape = RoundedCornerShape(12.dp),
                                        color = preset.previewColor,
                                        modifier = Modifier
                                            .size(width = 54.dp, height = 72.dp)
                                            .border(
                                                width = if (isSelected) 3.dp else 1.dp,
                                                color = if (isSelected) currentThemeColor.primary else Color.Gray.copy(alpha = 0.3f),
                                                shape = RoundedCornerShape(12.dp)
                                            )
                                    ) {
                                        if (isSelected) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    Icons.Default.Check,
                                                    contentDescription = "Selected",
                                                    tint = Color.White,
                                                    modifier = Modifier.size(24.dp)
                                                )
                                            }
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = preset.name,
                                        style = MaterialTheme.typography.labelSmall.copy(
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                        ),
                                        color = if (isSelected) currentThemeColor.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(24.dp))
            }

            // ══════════════════════════════════════════════════════════════════════
            // CATEGORY: CALLS, INCOMING SWIPE UI, RINGTONE, HELLO TUNE & AUDIO
            // ══════════════════════════════════════════════════════════════════════
            if (selectedCategory == SettingsCategory.ALL || selectedCategory == SettingsCategory.CALLS_AUDIO || selectedCategory == SettingsCategory.APPEARANCE) {
                SettingsSectionHeader("INCOMING CALL PICKUP UI & SWIPE GESTURES (iPHONE • SAMSUNG)")
                Surface(
                    shape = RoundedCornerShape(surfaceStyle.cornerRadiusDp.dp),
                    color = surfaceStyle.resolvedCardColor(isDarkModeGlobal),
                    border = BorderStroke(1.dp, surfaceStyle.resolvedBorderColor(isDarkModeGlobal)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .surfaceFinishOverlay(surfaceStyle, surfaceStyle.cornerRadiusDp.dp, CyberMint)
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = CyberMint.copy(alpha = 0.16f),
                                border = BorderStroke(1.dp, CyberMint.copy(alpha = 0.45f)),
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.Default.SwipeUp,
                                        contentDescription = null,
                                        tint = CyberMint,
                                        modifier = Modifier.size(22.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Incoming Call Style & Swipe Pickup",
                                    fontFamily = SpaceGroteskFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 16.sp,
                                    color = HudTextPrimary
                                )
                                Text(
                                    text = "Answer by swiping Up, Left, or Right with iPhone Liquid Glass or Samsung One UI rings",
                                    fontFamily = SpaceGroteskFontFamily,
                                    fontSize = 12.sp,
                                    color = HudTextSecondary
                                )
                            }
                        }

                        // 1. Incoming Call Screen Style Selector (iPhone Liquid Glass vs Samsung One UI)
                        Text(
                            text = "1. INCOMING CALL SCREEN AESTHETIC",
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                            color = currentThemeColor.primary
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            IncomingCallUiStyle.entries.forEach { styleItem ->
                                val isSelected = incomingCallStyle == styleItem
                                Surface(
                                    onClick = {
                                        themeManager.setIncomingCallStyle(styleItem)
                                        if (styleItem == IncomingCallUiStyle.SAMSUNG_ONE_UI &&
                                            incomingSwipeDirection == IncomingSwipeDirection.IPHONE_SLIDE_RIGHT
                                        ) {
                                            themeManager.setIncomingSwipeDirection(IncomingSwipeDirection.SAMSUNG_EXPAND_RING)
                                        }
                                    },
                                    shape = RoundedCornerShape(16.dp),
                                    color = if (isSelected) currentThemeColor.primary.copy(alpha = 0.16f) else surfaceStyle.resolvedElevatedColor(isDarkModeGlobal),
                                    border = BorderStroke(
                                        if (isSelected) 2.dp else 1.dp,
                                        if (isSelected) currentThemeColor.primary else surfaceStyle.resolvedBorderColor(isDarkModeGlobal)
                                    ),
                                    modifier = Modifier
                                        .weight(1f)
                                        .surfaceFinishOverlay(surfaceStyle, 16.dp, currentThemeColor.primary)
                                ) {
                                    Column(
                                        modifier = Modifier.padding(12.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp)
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Icon(
                                                imageVector = if (styleItem == IncomingCallUiStyle.IPHONE_LIQUID_GLASS) {
                                                    Icons.Default.AutoAwesome
                                                } else {
                                                    Icons.Default.RadioButtonChecked
                                                },
                                                contentDescription = null,
                                                tint = if (isSelected) currentThemeColor.primary else HudTextSecondary,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            if (isSelected) {
                                                Icon(
                                                    Icons.Default.CheckCircle,
                                                    contentDescription = "Selected",
                                                    tint = CyberMint,
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }
                                        }
                                        Text(
                                            text = styleItem.title,
                                            fontFamily = SpaceGroteskFontFamily,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 13.sp,
                                            color = HudTextPrimary
                                        )
                                        Text(
                                            text = styleItem.subtitle,
                                            fontFamily = SpaceGroteskFontFamily,
                                            fontSize = 11.sp,
                                            color = HudTextSecondary,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }

                        // 2. Multi-Directional Swipe Gesture Mode Selector
                        Text(
                            text = "2. CALL PICKUP SWIPE DIRECTION (UP • LEFT • RIGHT)",
                            fontFamily = JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp,
                            color = currentThemeColor.primary
                        )

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            IncomingSwipeDirection.entries.forEach { dirOption ->
                                val isSelected = incomingSwipeDirection == dirOption
                                Surface(
                                    onClick = {
                                        themeManager.setIncomingSwipeDirection(dirOption)
                                        if (dirOption == IncomingSwipeDirection.SAMSUNG_EXPAND_RING) {
                                            themeManager.setIncomingCallStyle(IncomingCallUiStyle.SAMSUNG_ONE_UI)
                                        } else if (dirOption == IncomingSwipeDirection.IPHONE_SLIDE_RIGHT) {
                                            themeManager.setIncomingCallStyle(IncomingCallUiStyle.IPHONE_LIQUID_GLASS)
                                        }
                                    },
                                    shape = RoundedCornerShape(14.dp),
                                    color = if (isSelected) CyberMint.copy(alpha = 0.14f) else surfaceStyle.resolvedElevatedColor(isDarkModeGlobal),
                                    border = BorderStroke(
                                        if (isSelected) 1.5.dp else 1.dp,
                                        if (isSelected) CyberMint else surfaceStyle.resolvedBorderColor(isDarkModeGlobal)
                                    ),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 14.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = dirOption.title,
                                                fontFamily = SpaceGroteskFontFamily,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 13.sp,
                                                color = HudTextPrimary
                                            )
                                            Text(
                                                text = dirOption.subtitle,
                                                fontFamily = SpaceGroteskFontFamily,
                                                fontSize = 11.sp,
                                                color = HudTextSecondary
                                            )
                                        }
                                        RadioButton(
                                            selected = isSelected,
                                            onClick = {
                                                themeManager.setIncomingSwipeDirection(dirOption)
                                            },
                                            colors = RadioButtonDefaults.colors(selectedColor = CyberMint)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(20.dp))
            }

            if (selectedCategory == SettingsCategory.ALL || selectedCategory == SettingsCategory.CALLS_AUDIO) {
                // Audio & Quality Settings Section
                SettingsSectionHeader("AUDIO & QUALITY (WEBRTC)")
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = surfaceStyle.resolvedCardColor(isDarkModeGlobal),
                    border = BorderStroke(1.dp, surfaceStyle.resolvedBorderColor(isDarkModeGlobal)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .surfaceFinishOverlay(surfaceStyle, 16.dp, currentThemeColor.primary)
                ) {
                    Column {
                        SettingsSwitchTile(
                            title = "Hardware Noise Suppression",
                            subtitle = "Reduces ambient background noise during calls",
                        icon = Icons.Default.GraphicEq,
                        checked = isNoiseSuppressionOn,
                        onCheckedChange = { isNoiseSuppressionOn = it }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                    SettingsSwitchTile(
                        title = "Acoustic Echo Cancellation",
                        subtitle = "Prevents speaker echo during speakerphone calls",
                        icon = Icons.Default.Hearing,
                        checked = isEchoCancellationOn,
                        onCheckedChange = { isEchoCancellationOn = it }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f))
                    SettingsSwitchTile(
                        title = "Low Data Mode",
                        subtitle = "Caps Opus voice at 16–20 kbps for weak 4G networks",
                        icon = Icons.Default.DataUsage,
                        checked = isDataSaverOn,
                        onCheckedChange = { enabled ->
                            isDataSaverOn = enabled
                            dialerPrefs.edit().putBoolean("low_data_mode", enabled).apply()
                            com.example.webrtc.WebRtcEngine.getInstanceIfCreated()?.refreshAudioSenderBitrate()
                        }
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Notifications & Ringing
            SettingsSectionHeader("Call Ringtone & Sounds")
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    // Current Ringtone Display
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = currentThemeColor.primary.copy(alpha = 0.15f),
                            modifier = Modifier.size(42.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Default.MusicNote,
                                    contentDescription = null,
                                    tint = currentThemeColor.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "App Call Ringtone",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                            )
                            Text(
                                text = appRingtoneState.second,
                                style = MaterialTheme.typography.bodyMedium,
                                color = currentThemeColor.primary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }

                        // Preview Play/Stop Button
                        IconButton(
                            onClick = {
                                if (isPreviewPlaying) {
                                    LksRingtoneManager.stopPreview()
                                    audioPreviewState = SettingsAudioPreviewState.IDLE
                                } else {
                                    com.example.util.LksCallerTuneManager.stopPreview()
                                    val started = LksRingtoneManager.playPreview(context, appRingtoneState.first) {
                                        if (audioPreviewState == SettingsAudioPreviewState.RINGTONE_PLAYING) {
                                            audioPreviewState = SettingsAudioPreviewState.IDLE
                                        }
                                    }
                                    audioPreviewState = if (started) {
                                        SettingsAudioPreviewState.RINGTONE_PLAYING
                                    } else {
                                        SettingsAudioPreviewState.IDLE
                                    }
                                }
                            }
                        ) {
                            Icon(
                                if (isPreviewPlaying) Icons.Default.StopCircle else Icons.Default.PlayCircle,
                                contentDescription = if (isPreviewPlaying) "Stop Preview" else "Play Preview",
                                tint = if (isPreviewPlaying) MaterialTheme.colorScheme.error else GreenCall,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    // Buttons Row (System Ringtone & Custom Song File)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = {
                                val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                                    putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_RINGTONE)
                                    putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Select Call Ringtone")
                                    putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, appRingtoneState.first)
                                    putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                                    putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                                }
                                systemRingtoneLauncher.launch(intent)
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.NotificationsActive, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("System Ringtones", fontSize = 12.sp)
                        }

                        Button(
                            onClick = {
                                audioFileLauncher.launch(arrayOf("audio/*"))
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = currentThemeColor.primary)
                        ) {
                            Icon(Icons.Default.AudioFile, contentDescription = null, modifier = Modifier.size(16.dp), tint = Color.White)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text("Pick Song File", fontSize = 12.sp, color = Color.White)
                        }
                    }

                    // Reset to System Default Option
                    TextButton(
                        onClick = {
                            LksRingtoneManager.stopPreview()
                            if (isPreviewPlaying) audioPreviewState = SettingsAudioPreviewState.IDLE
                            LksRingtoneManager.resetAppRingtoneToDefault(context)
                            appRingtoneState = LksRingtoneManager.getAppRingtone(context)
                            Toast.makeText(context, "Reset to System Default Ringtone", Toast.LENGTH_SHORT).show()
                        },
                        modifier = Modifier.align(Alignment.End)
                    ) {
                        Text("Reset to System Default", style = MaterialTheme.typography.labelMedium)
                    }

                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                        modifier = Modifier.padding(vertical = 4.dp)
                    )

                    SettingsSwitchTile(
                        title = "Vibrate on Incoming Call",
                        subtitle = "Vibrate device for incoming VoIP calls",
                        icon = Icons.Default.Vibration,
                        checked = isVibrateOn,
                        onCheckedChange = { isVibrateOn = it }
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // ── Caller Tune (Hello Tune) Section ──────────────────────────────────
            SettingsSectionHeader("Caller Tune (Hello Tune)")
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = Color(0xFF6750A4).copy(alpha = 0.15f),
                            modifier = Modifier.size(44.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Default.RingVolume,
                                    contentDescription = null,
                                    tint = Color(0xFF6750A4),
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Hello Tune for Callers",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                            )
                            Text(
                                text = if (callerTuneState.isConfigured) callerTuneState.title else "Default Ringback Tone (None set)",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (callerTuneState.isConfigured) Color(0xFF6750A4) else MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (callerTuneState.isConfigured && callerTuneState.artist.isNotBlank()) {
                                Text(
                                    text = callerTuneState.artist,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        // Play/Stop Preview Button
                        if (callerTuneState.isConfigured) {
                            IconButton(
                                onClick = {
                                    if (isCallerTunePreviewPlaying || isCallerTuneLoading) {
                                        com.example.util.LksCallerTuneManager.stopPreview()
                                        audioPreviewState = SettingsAudioPreviewState.IDLE
                                    } else {
                                        LksRingtoneManager.stopPreview()
                                        audioPreviewState = SettingsAudioPreviewState.CALLER_TUNE_LOADING
                                        coroutineScope.launch {
                                            try {
                                                val localTune = com.example.util.LksCallerTuneManager.getMyCallerTune(context)
                                                if (localTune.isConfigured && localTune != callerTuneState) {
                                                    callerTuneState = localTune
                                                }
                                                val activeTune = localTune.takeIf { it.isConfigured } ?: callerTuneState
                                                val started = com.example.util.LksCallerTuneManager.playTuneWithAutoRecovery(
                                                    context = context,
                                                    info = activeTune,
                                                    onStarted = {
                                                        audioPreviewState = SettingsAudioPreviewState.CALLER_TUNE_PLAYING
                                                    },
                                                    onCompletion = {
                                                        audioPreviewState = SettingsAudioPreviewState.IDLE
                                                    }
                                                )
                                                // Refresh callerTuneState if getMyCallerTune has updated during recovery/download
                                                val refreshedTune = com.example.util.LksCallerTuneManager.getMyCallerTune(context)
                                                if (refreshedTune.isConfigured && refreshedTune != callerTuneState) {
                                                    callerTuneState = refreshedTune
                                                }
                                                if (!started) {
                                                    audioPreviewState = SettingsAudioPreviewState.IDLE
                                                    val errorMsg = if (activeTune.title.isNotBlank()) {
                                                        "Could not play '${activeTune.title}'. Check connection or try picking another tune."
                                                    } else {
                                                        "Could not load or play caller tune."
                                                    }
                                                    Toast.makeText(context, errorMsg, Toast.LENGTH_SHORT).show()
                                                }
                                            } catch (e: Exception) {
                                                audioPreviewState = SettingsAudioPreviewState.IDLE
                                                Toast.makeText(context, "Playback error: ${e.message ?: "Failed to play tune"}", Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                }
                            ) {
                                if (isCallerTuneLoading) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(24.dp),
                                        color = GreenCall,
                                        strokeWidth = 2.5.dp
                                    )
                                } else {
                                    Icon(
                                        if (isCallerTunePreviewPlaying) Icons.Default.StopCircle else Icons.Default.PlayCircle,
                                        contentDescription = if (isCallerTunePreviewPlaying) "Stop Preview" else "Play Preview",
                                        tint = if (isCallerTunePreviewPlaying) MaterialTheme.colorScheme.error else GreenCall,
                                        modifier = Modifier.size(32.dp)
                                    )
                                }
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Text(
                        text = "People who call you will hear this song while their call is ringing instead of standard beep.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Spacer(modifier = Modifier.height(14.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                com.example.util.LksCallerTuneManager.stopPreview()
                                audioPreviewState = SettingsAudioPreviewState.IDLE
                                overlay = SettingsOverlay.CallerTunePicker
                            },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF6750A4))
                        ) {
                            Icon(Icons.Default.MusicNote, contentDescription = null, modifier = Modifier.size(16.dp), tint = Color.White)
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(if (callerTuneState.isConfigured) "Change Caller Tune" else "Set Caller Tune", fontSize = 12.sp, color = Color.White, fontWeight = FontWeight.Bold)
                        }

                        if (callerTuneState.isConfigured) {
                            OutlinedButton(
                                onClick = {
                                    com.example.util.LksCallerTuneManager.stopPreview()
                                    audioPreviewState = SettingsAudioPreviewState.IDLE
                                    com.example.util.LksCallerTuneManager.removeMyCallerTune(context)
                                    com.example.data.repository.FirebaseManager.getInstance(context).removeCallerTune()
                                    callerTuneState = com.example.util.CallerTuneInfo()
                                    Toast.makeText(context, "Caller Tune removed. Reverted to standard ringback tone.", Toast.LENGTH_SHORT).show()
                                },
                                shape = RoundedCornerShape(12.dp)
                            ) {
                                Icon(Icons.Default.DeleteOutline, contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.error)
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Remove", fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
            }

            // ══════════════════════════════════════════════════════════════════════
            // CATEGORY: 24/7 CALL READINESS & BATTERY SAVER
            // ══════════════════════════════════════════════════════════════════════
            if (selectedCategory == SettingsCategory.ALL || selectedCategory == SettingsCategory.BATTERY_OEM) {
            // Background Calls & Battery Saver Section
            SettingsSectionHeader("Background Calls & Battery Saver")
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = (if (isIgnoringBattery) GreenCall else currentThemeColor.primary).copy(alpha = 0.15f),
                            modifier = Modifier.size(40.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (isIgnoringBattery) Icons.Default.BatteryChargingFull else Icons.Default.BatteryAlert,
                                    contentDescription = null,
                                    tint = if (isIgnoringBattery) GreenCall else currentThemeColor.primary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "24/7 Call Reception",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                            )
                            Text(
                                text = if (isIgnoringBattery)
                                    "Unrestricted — calls ring instantly even in Battery Saver & Deep Sleep mode."
                                else
                                    "Optimized — incoming calls may be delayed when Battery Saver is active.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    if (!isIgnoringBattery && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Button(
                            onClick = {
                                try {
                                    val intent = Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                                        data = Uri.parse("package:${context.packageName}")
                                    }
                                    context.startActivity(intent)
                                } catch (_: Exception) {
                                    try {
                                        val intent = Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                        context.startActivity(intent)
                                    } catch (_: Exception) {}
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = currentThemeColor.primary)
                        ) {
                            Icon(Icons.Default.Bolt, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Allow Unrestricted Background Calling", fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            // Universal OEM RAM & Autostart Section
            val oemBrand = com.example.util.UniversalOemAutostartHelper.getDeviceBrand()
            Spacer(modifier = Modifier.height(24.dp))
            SettingsSectionHeader("${oemBrand.displayName} Protection")
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Surface(
                            shape = CircleShape,
                            color = TealPrimary.copy(alpha = 0.15f),
                            modifier = Modifier.size(40.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.Security,
                                    contentDescription = null,
                                    tint = TealPrimary,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(14.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "${oemBrand.displayName} Call Readiness",
                                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                            )
                            Text(
                                text = "To receive calls 24/7 even after clearing Recent Apps, enable Autostart and keep RB Dialer in RAM.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    // 1-Tap Autostart Button
                    Button(
                        onClick = { com.example.util.UniversalOemAutostartHelper.openAutostartSettings(context) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = TealPrimary)
                    ) {
                        Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp), tint = Color.White)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("1. ${oemBrand.autostartStepTitle}", fontWeight = FontWeight.Bold, color = Color.White)
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // 1-Tap Battery No Restrictions Button
                    OutlinedButton(
                        onClick = { com.example.util.UniversalOemAutostartHelper.openBatterySettings(context) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.BatteryChargingFull, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("2. ${oemBrand.batteryStepTitle}")
                    }

                    if (oemBrand == com.example.util.UniversalOemAutostartHelper.OemBrand.XIAOMI) {
                        Spacer(modifier = Modifier.height(8.dp))

                        // 1-Tap Other Permissions (Lock Screen & Pop-up Windows)
                        OutlinedButton(
                            onClick = { com.example.util.UniversalOemAutostartHelper.openSpecialPermissionsSettings(context) },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.NotificationsActive, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("3. Allow 'Show on Lock screen' & Pop-ups")
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Tip: Lock in Recents
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.5f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.Lock, contentDescription = null, tint = GreenCall, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Tip: ${oemBrand.ramLockTip}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
            }

            // ══════════════════════════════════════════════════════════════════════
            // CATEGORY: PRIVACY, DO NOT DISTURB & ENCRYPTION
            // ══════════════════════════════════════════════════════════════════════
            if (selectedCategory == SettingsCategory.ALL || selectedCategory == SettingsCategory.PRIVACY) {
            // Call Privacy & Do Not Disturb Section
            SettingsSectionHeader("Call Privacy & Do Not Disturb")
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(vertical = 4.dp)) {
                    // DND Switch Tile
                    SettingsSwitchTile(
                        title = "Do Not Disturb (DND)",
                        subtitle = "Silently decline all incoming calls without ringing",
                        icon = Icons.Default.DoNotDisturbOn,
                        checked = isDndEnabled,
                        onCheckedChange = { enabled ->
                            firebaseManager.setDndEnabled(enabled)
                            Toast.makeText(
                                context,
                                if (enabled) "Do Not Disturb enabled" else "Do Not Disturb disabled",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    )

                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                    )

                    // Blocked Numbers Tile & Management
                    Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = MaterialTheme.colorScheme.error.copy(alpha = 0.15f),
                                modifier = Modifier.size(40.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.Default.Block,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Blocked Numbers (${blockedNumbers.size})",
                                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                                )
                                Text(
                                    text = "Calls from blocked numbers are auto-declined",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(onClick = { overlay = SettingsOverlay.BlockNumber }) {
                                Icon(
                                    Icons.Default.AddCircle,
                                    contentDescription = "Block a number",
                                    tint = currentThemeColor.primary,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                        }

                        val blockedUsersInfo = remember(blockedNumbers, registeredUsers, syncedContacts) {
                            blockedNumbers.map { firebaseManager.resolveBlockedContactInfo(it) }
                        }

                        if (blockedUsersInfo.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(12.dp))
                            Column(
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                blockedUsersInfo.forEach { info ->
                                    Surface(
                                        shape = RoundedCornerShape(14.dp),
                                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.6f),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Row(
                                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            BlockedContactAvatar(
                                                name = info.displayName,
                                                profilePicBase64 = info.profilePictureUrl,
                                                size = 42.dp
                                            )
                                            Spacer(modifier = Modifier.width(12.dp))
                                            Column(modifier = Modifier.weight(1f)) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    Text(
                                                        text = info.displayName,
                                                        style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.SemiBold),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    if (info.isLksUser) {
                                                        Spacer(modifier = Modifier.width(6.dp))
                                                        Surface(
                                                            color = GreenCall.copy(alpha = 0.15f),
                                                            shape = RoundedCornerShape(6.dp)
                                                        ) {
                                                            Text(
                                                                text = "RB",
                                                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                                color = GreenCall,
                                                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                                            )
                                                        }
                                                    }
                                                }
                                                Spacer(modifier = Modifier.height(2.dp))
                                                Text(
                                                    text = info.phoneNumber,
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                if (info.statusMessage.isNotBlank() && info.statusMessage != "Available on LKS DIALER" && info.statusMessage != "Available on RB DIALER") {
                                                    Text(
                                                        text = info.statusMessage,
                                                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }
                                            Spacer(modifier = Modifier.width(8.dp))
                                            OutlinedButton(
                                                onClick = {
                                                    firebaseManager.unblockNumber(info.phoneNumber)
                                                    Toast.makeText(context, "Unblocked ${info.displayName}", Toast.LENGTH_SHORT).show()
                                                },
                                                colors = ButtonDefaults.outlinedButtonColors(
                                                    contentColor = MaterialTheme.colorScheme.error
                                                ),
                                                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                                                shape = RoundedCornerShape(10.dp),
                                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                                modifier = Modifier.height(34.dp)
                                            ) {
                                                Text("Unblock", style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold))
                                            }
                                        }
                                    }
                                }
                            }
                        } else {
                            Spacer(modifier = Modifier.height(10.dp))
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.35f),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Default.CheckCircle,
                                        contentDescription = null,
                                        tint = GreenCall,
                                        modifier = Modifier.size(24.dp)
                                    )
                                    Spacer(modifier = Modifier.width(12.dp))
                                    Column {
                                        Text(
                                            text = "No Blocked Callers",
                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold)
                                        )
                                        Text(
                                            text = "All callers can reach you normally.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
            }

            // ══════════════════════════════════════════════════════════════════════
            // CATEGORY: STORAGE, LINKED DEVICES & WEB
            // ══════════════════════════════════════════════════════════════════════
            if (selectedCategory == SettingsCategory.ALL || selectedCategory == SettingsCategory.STORAGE_WEB) {
            SettingsSectionHeader("Linked Devices & Web")
            Surface(
                shape = RoundedCornerShape(surfaceStyle.cornerRadiusDp.dp),
                color = surfaceStyle.cardColor,
                border = BorderStroke(1.dp, surfaceStyle.borderColor),
                modifier = Modifier
                    .fillMaxWidth()
                    .surfaceFinishOverlay(surfaceStyle, surfaceStyle.cornerRadiusDp.dp, currentThemeColor.primary)
                    .clickable { onNavigateToLinkedDevices() }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(
                        shape = CircleShape,
                        color = currentThemeColor.primary.copy(alpha = 0.15f),
                        modifier = Modifier.size(46.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Default.QrCodeScanner,
                                contentDescription = null,
                                tint = currentThemeColor.primary,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(14.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Linked Devices",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Scan QR code to log into RB Dialer Web on your computer",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Icon(
                        Icons.Default.ChevronRight,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.outline,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // ── Storage and Data Section ────────────────────────────────────────
            SettingsSectionHeader("Storage and Data")
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(18.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "Chat Storage Usage",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                            )
                            Text(
                                text = "Free space and manage ranked chat sizes",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = TealPrimary.copy(alpha = 0.15f)
                        ) {
                            val chatBytes = storageSummary?.totalChatBytes ?: 0L
                            val kb = chatBytes / 1024.0
                            val mb = kb / 1024.0
                            val gb = mb / 1024.0
                            val sizeText = when {
                                gb >= 1.0 -> String.format("%.1f GB", gb)
                                mb >= 1.0 -> String.format("%.1f MB", mb)
                                kb >= 1.0 -> String.format("%.1f KB", kb)
                                else -> "$chatBytes B"
                            }
                            Text(
                                text = sizeText,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = TealPrimary,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Button(
                        onClick = onNavigateToStorage,
                        colors = ButtonDefaults.buttonColors(containerColor = TealPrimary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Default.Storage, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Manage Storage & Ranked Chats", fontWeight = FontWeight.Bold)
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = { overlay = SettingsOverlay.ClearMediaConfirm },
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Clear All Media", style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold))
                        }
                        OutlinedButton(
                            onClick = { overlay = SettingsOverlay.ClearAllConfirm },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                            border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Clear All Chats", style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold))
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
            }

            if (selectedCategory == SettingsCategory.ALL || selectedCategory == SettingsCategory.PRIVACY) {
            // Security & Privacy
            SettingsSectionHeader("Security & Encryption")
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Lock, contentDescription = null, tint = currentThemeColor.primary)
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "End-to-End Encryption",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                            )
                            Text(
                                text = "All media packets are encrypted using DTLS-SRTP. Neither server nor relay can decrypt media.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
            }

            // ══════════════════════════════════════════════════════════════════════
            // CATEGORY: SYSTEM, LOGS, UPDATES & CREATOR
            // ══════════════════════════════════════════════════════════════════════
            if (selectedCategory == SettingsCategory.ALL || selectedCategory == SettingsCategory.SYSTEM) {
            // Diagnostics, System Logs & Crash Reports
            SettingsSectionHeader("Diagnostics, Logs & Bug Reports")
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    // Shake to report switch
                    SettingsSwitchTile(
                        title = "Shake Device to Report Issue",
                        subtitle = "Shaking the phone captures system state & logs to send to developers",
                        icon = Icons.Default.Vibration,
                        checked = isShakeEnabled,
                        onCheckedChange = { enabled ->
                            isShakeEnabled = enabled
                            dialerPrefs.edit().putBoolean("shake_to_report_enabled", enabled).apply()
                            Toast.makeText(
                                context,
                                if (enabled) "Shake to report enabled" else "Shake to report disabled",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    )

                    HorizontalDivider(
                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.3f),
                        modifier = Modifier.padding(vertical = 12.dp)
                    )

                    // Send diagnostic logs button
                    Button(
                        onClick = { overlay = SettingsOverlay.Diagnostics },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = TealPrimary)
                    ) {
                        Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp), tint = Color.White)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Send Diagnostic Report to Cloud", fontWeight = FontWeight.Bold, color = Color.White)
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    // View live logs button
                    OutlinedButton(
                        onClick = { overlay = SettingsOverlay.LiveLogs },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(Icons.Default.Terminal, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("View Live System & Audio Logs")
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    // Diagnostic info badge
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.5f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Default.Info, contentDescription = null, tint = currentThemeColor.primary, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} • Android ${android.os.Build.VERSION.RELEASE} • Buffer: ${com.example.util.logging.LksLogger.getLogCount()} lines",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // App Updates & Version Card
            SettingsSectionHeader("App Updates & Releases")
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            val currentVersion = remember {
                                try {
                                    context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: com.example.BuildConfig.VERSION_NAME
                                } catch (_: Exception) {
                                    com.example.BuildConfig.VERSION_NAME
                                }
                            }
                            Text(
                                text = "RB Dialer v$currentVersion",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Build ${com.example.BuildConfig.VERSION_CODE} • GitHub Releases",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Surface(
                            shape = RoundedCornerShape(20.dp),
                            color = TealPrimary.copy(alpha = 0.15f)
                        ) {
                            Text(
                                text = "Official",
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                color = TealPrimary
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    Button(
                        onClick = {
                            if (!isCheckingForUpdate) {
                                coroutineScope.launch {
                                    isCheckingForUpdate = true
                                    try {
                                        val info = gitHubUpdater.checkForUpdates(force = true)
                                        if (info != null) {
                                            overlay = SettingsOverlay.UpdateAvailable(info)
                                        } else {
                                            Toast.makeText(context, "You are using the latest version of RB Dialer!", Toast.LENGTH_SHORT).show()
                                        }
                                    } catch (e: Exception) {
                                        Toast.makeText(context, "Failed to check for updates: ${e.message}", Toast.LENGTH_SHORT).show()
                                    } finally {
                                        isCheckingForUpdate = false
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = currentThemeColor.primary),
                        enabled = !isCheckingForUpdate
                    ) {
                        if (isCheckingForUpdate) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                color = Color.White,
                                strokeWidth = 2.dp
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Checking GitHub for Updates...", fontWeight = FontWeight.Bold, color = Color.White)
                        } else {
                            Icon(Icons.Default.SystemUpdate, contentDescription = null, modifier = Modifier.size(18.dp), tint = Color.White)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Check for Updates Now", fontWeight = FontWeight.Bold, color = Color.White)
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Developer Profile Highlight Card
            SettingsSectionHeader("Developer & Creator")
            Surface(
                shape = RoundedCornerShape(surfaceStyle.cornerRadiusDp.dp),
                color = surfaceStyle.cardColor,
                border = BorderStroke(1.dp, surfaceStyle.borderColor),
                modifier = Modifier
                    .fillMaxWidth()
                    .surfaceFinishOverlay(surfaceStyle, surfaceStyle.cornerRadiusDp.dp, currentThemeColor.primary)
                    .clip(RoundedCornerShape(surfaceStyle.cornerRadiusDp.dp))
                    .clickable { overlay = SettingsOverlay.DeveloperProfile }
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.dev_subhojit),
                        contentDescription = "Subhojit Paul",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(64.dp)
                            .clip(CircleShape)
                            .border(2.5.dp, currentThemeColor.primary, CircleShape)
                    )
                    Spacer(modifier = Modifier.width(16.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Subhojit Paul",
                            style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = "Creator & Lead Developer",
                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                            color = currentThemeColor.primary
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                Icons.Default.Language,
                                contentDescription = null,
                                tint = GreenCall,
                                modifier = Modifier.size(14.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = "subhojit-paul.pages.dev",
                                style = MaterialTheme.typography.labelSmall,
                                color = GreenCall
                            )
                        }
                    }
                    Icon(
                        Icons.Default.ChevronRight,
                        contentDescription = "View Profile",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
            }

            Spacer(modifier = Modifier.height(40.dp))
        }
    }
}

private enum class SettingsAudioPreviewState {
    IDLE,
    RINGTONE_PLAYING,
    CALLER_TUNE_LOADING,
    CALLER_TUNE_PLAYING
}

private sealed interface SettingsOverlay {
    data object None : SettingsOverlay
    data object DeveloperProfile : SettingsOverlay
    data object BlockNumber : SettingsOverlay
    data object Diagnostics : SettingsOverlay
    data object LiveLogs : SettingsOverlay
    data class UpdateAvailable(val info: UpdateInfo) : SettingsOverlay
    data class SongTrimmer(val uri: Uri, val title: String) : SettingsOverlay
    data object CallerTunePicker : SettingsOverlay
    data object ClearMediaConfirm : SettingsOverlay
    data object ClearAllConfirm : SettingsOverlay
}

@Composable
fun DeveloperProfileDialog(
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val currentThemeColor = LocalThemeColor.current
    val clipboardManager = LocalClipboardManager.current
    val websiteUrl = "https://subhojit-paul.pages.dev/"

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF131F24),
        shape = RoundedCornerShape(24.dp),
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // Profile picture with glowing border
                Surface(
                    shape = CircleShape,
                    color = currentThemeColor.primary.copy(alpha = 0.2f),
                    modifier = Modifier.padding(4.dp)
                ) {
                    Image(
                        painter = painterResource(id = R.drawable.dev_subhojit),
                        contentDescription = "Subhojit Paul",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .size(110.dp)
                            .clip(CircleShape)
                            .border(3.dp, currentThemeColor.primary, CircleShape)
                    )
                }

                Spacer(modifier = Modifier.height(16.dp))

                Text(
                    text = "Subhojit Paul",
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = Color.White
                )

                Spacer(modifier = Modifier.height(4.dp))

                Surface(
                    color = currentThemeColor.primary.copy(alpha = 0.15f),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        text = "🚀 Creator & Lead Engineer • RB DIALER",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = currentThemeColor.primary,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }

                Spacer(modifier = Modifier.height(14.dp))

                Text(
                    text = "Architected & developed RB DIALER with end-to-end WebRTC peer-to-peer VoIP, ultra low-latency audio/video routing, and cross-platform communication.",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.75f),
                    textAlign = TextAlign.Center,
                    lineHeight = 18.sp
                )

                Spacer(modifier = Modifier.height(20.dp))

                // Website URL box
                Surface(
                    color = Color.White.copy(alpha = 0.07f),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Language, contentDescription = null, tint = GreenCall, modifier = Modifier.size(18.dp))
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "subhojit-paul.pages.dev",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                color = Color.White
                            )
                        }
                        IconButton(
                            onClick = {
                                clipboardManager.setText(AnnotatedString(websiteUrl))
                                Toast.makeText(context, "Website link copied!", Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = "Copy link", tint = Color.LightGray, modifier = Modifier.size(16.dp))
                        }
                    }
                }

                Spacer(modifier = Modifier.height(16.dp))

                // Visit Website Action Button
                Button(
                    onClick = {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(websiteUrl))
                        context.startActivity(intent)
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = currentThemeColor.primary),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                ) {
                    Icon(Icons.Default.OpenInBrowser, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Visit Official Website", fontWeight = FontWeight.Bold)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Close", color = Color.Gray)
            }
        }
    )
}

@Composable
private fun SettingsSectionHeader(title: String) {
    val themeColor = LocalThemeColor.current
    Text(
        text = title,
        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
        color = themeColor.primary,
        modifier = Modifier.padding(bottom = 8.dp, start = 4.dp)
    )
}

@Composable
private fun SettingsSwitchTile(
    title: String,
    subtitle: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val themeColor = LocalThemeColor.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f)
        ) {
            Icon(imageVector = icon, contentDescription = null, tint = themeColor.primary)
            Spacer(modifier = Modifier.width(16.dp))
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold)
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = themeColor.primary
            )
        )
    }
}

@Composable
private fun BlockedContactAvatar(
    name: String,
    profilePicBase64: String,
    size: androidx.compose.ui.unit.Dp
) {
    val bitmap = remember(profilePicBase64) {
        if (profilePicBase64.isNotBlank()) {
            try {
                val decoded = Base64.decode(profilePicBase64, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(decoded, 0, decoded.size)?.asImageBitmap()
            } catch (_: Exception) {
                null
            }
        } else null
    }

    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = name,
            modifier = Modifier
                .size(size)
                .clip(CircleShape),
            contentScale = ContentScale.Crop
        )
    } else {
        val initial = name.firstOrNull { it.isLetterOrDigit() }?.uppercaseChar()?.toString() ?: "#"
        Surface(
            modifier = Modifier.size(size),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.4f)
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = initial,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BlockNumberPickerModal(
    firebaseManager: FirebaseManager,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val currentThemeColor = LocalThemeColor.current
    val callLogs by firebaseManager.callLogs.collectAsState()
    val syncedContacts by firebaseManager.syncedContacts.collectAsState()
    val blockedNumbers by firebaseManager.blockedNumbers.collectAsState()

    var selectedTab by remember { mutableStateOf(0) }
    val tabTitles = listOf("Recent Calls", "Contacts", "Manual")

    var manualNumberInput by remember { mutableStateOf("") }
    var contactSearchQuery by remember { mutableStateOf("") }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .fillMaxWidth(0.92f)
                .fillMaxHeight(0.80f)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(20.dp)
            ) {
                // Header
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.error.copy(alpha = 0.15f),
                        modifier = Modifier.size(38.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Default.Block,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Block a Caller",
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold)
                        )
                        Text(
                            text = "Blocked numbers cannot ring your phone",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "Close", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Tab Selector
                TabRow(
                    selectedTabIndex = selectedTab,
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                    modifier = Modifier.clip(RoundedCornerShape(12.dp)),
                    indicator = {},
                    divider = {}
                ) {
                    tabTitles.forEachIndexed { index, title ->
                        val isSelected = selectedTab == index
                        Tab(
                            selected = isSelected,
                            onClick = { selectedTab = index },
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(
                                    if (isSelected) currentThemeColor.primary
                                    else Color.Transparent
                                ),
                            text = {
                                Text(
                                    text = title,
                                    color = if (isSelected) Color.White else MaterialTheme.colorScheme.onSurface,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    fontSize = 12.sp,
                                    maxLines = 1
                                )
                            }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(14.dp))

                // Tab Content
                Box(modifier = Modifier.weight(1f)) {
                    when (selectedTab) {
                        0 -> {
                            // Recent Calls Tab
                            val distinctRecents = remember(callLogs) {
                                callLogs.distinctBy { it.otherPartyNumber }
                            }

                            if (distinctRecents.isEmpty()) {
                                Box(
                                    modifier = Modifier.fillMaxSize(),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Icon(
                                            Icons.Default.History,
                                            contentDescription = null,
                                            modifier = Modifier.size(44.dp),
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                                        )
                                        Spacer(modifier = Modifier.height(8.dp))
                                        Text(
                                            "No recent calls found",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            } else {
                                LazyColumn(
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                    modifier = Modifier.fillMaxSize()
                                ) {
                                    items(distinctRecents, key = { it.id.ifBlank { it.otherPartyNumber } }) { log ->
                                        val isBlocked = blockedNumbers.any {
                                            it == log.otherPartyNumber || ContactsHelper.numbersMatch(it, log.otherPartyNumber)
                                        }
                                        Surface(
                                            shape = RoundedCornerShape(12.dp),
                                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                                            modifier = Modifier.fillMaxWidth()
                                        ) {
                                            Row(
                                                modifier = Modifier.padding(10.dp),
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                BlockedContactAvatar(
                                                    name = log.otherPartyName,
                                                    profilePicBase64 = log.otherPartyProfilePic,
                                                    size = 38.dp
                                                )
                                                Spacer(modifier = Modifier.width(10.dp))
                                                Column(modifier = Modifier.weight(1f)) {
                                                    Text(
                                                        text = log.otherPartyName,
                                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    Text(
                                                        text = log.otherPartyNumber,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                                    )
                                                }
                                                if (isBlocked) {
                                                    Surface(
                                                        color = MaterialTheme.colorScheme.error.copy(alpha = 0.12f),
                                                        shape = RoundedCornerShape(6.dp)
                                                    ) {
                                                        Text(
                                                            text = "Blocked",
                                                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                            color = MaterialTheme.colorScheme.error,
                                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                        )
                                                    }
                                                } else {
                                                    Button(
                                                        onClick = {
                                                            firebaseManager.blockNumber(log.otherPartyNumber)
                                                            Toast.makeText(context, "Blocked ${log.otherPartyName}", Toast.LENGTH_SHORT).show()
                                                        },
                                                        colors = ButtonDefaults.buttonColors(
                                                            containerColor = MaterialTheme.colorScheme.error
                                                        ),
                                                        shape = RoundedCornerShape(8.dp),
                                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                                        modifier = Modifier.height(32.dp)
                                                    ) {
                                                        Text("Block", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        1 -> {
                            // Contacts Tab
                            val filteredContacts = remember(syncedContacts, contactSearchQuery) {
                                if (contactSearchQuery.isBlank()) syncedContacts
                                else syncedContacts.filter {
                                    it.name.contains(contactSearchQuery, ignoreCase = true) ||
                                    it.phoneNumber.contains(contactSearchQuery)
                                }
                            }

                            Column(modifier = Modifier.fillMaxSize()) {
                                OutlinedTextField(
                                    value = contactSearchQuery,
                                    onValueChange = { contactSearchQuery = it },
                                    placeholder = { Text("Search contacts...", fontSize = 13.sp) },
                                    leadingIcon = {
                                        Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(18.dp))
                                    },
                                    trailingIcon = {
                                        if (contactSearchQuery.isNotEmpty()) {
                                            IconButton(onClick = { contactSearchQuery = "" }) {
                                                Icon(Icons.Default.Clear, contentDescription = "Clear", modifier = Modifier.size(16.dp))
                                            }
                                        }
                                    },
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
                                )

                                if (filteredContacts.isEmpty()) {
                                    Box(
                                        modifier = Modifier.fillMaxSize(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            "No contacts found",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                } else {
                                    LazyColumn(
                                        verticalArrangement = Arrangement.spacedBy(8.dp),
                                        modifier = Modifier.fillMaxSize()
                                    ) {
                                        items(filteredContacts, key = { it.id.ifBlank { it.phoneNumber } }) { contact ->
                                            val isBlocked = blockedNumbers.any {
                                                it == contact.phoneNumber || ContactsHelper.numbersMatch(it, contact.phoneNumber)
                                            }
                                            Surface(
                                                shape = RoundedCornerShape(12.dp),
                                                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                                                modifier = Modifier.fillMaxWidth()
                                            ) {
                                                Row(
                                                    modifier = Modifier.padding(10.dp),
                                                    verticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    BlockedContactAvatar(
                                                        name = contact.name,
                                                        profilePicBase64 = contact.profilePictureUrl,
                                                        size = 38.dp
                                                    )
                                                    Spacer(modifier = Modifier.width(10.dp))
                                                    Column(modifier = Modifier.weight(1f)) {
                                                        Text(
                                                            text = contact.name,
                                                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                                            maxLines = 1,
                                                            overflow = TextOverflow.Ellipsis
                                                        )
                                                        Text(
                                                            text = contact.phoneNumber,
                                                            style = MaterialTheme.typography.bodySmall,
                                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                                        )
                                                    }
                                                    if (isBlocked) {
                                                        Surface(
                                                            color = MaterialTheme.colorScheme.error.copy(alpha = 0.12f),
                                                            shape = RoundedCornerShape(6.dp)
                                                        ) {
                                                            Text(
                                                                text = "Blocked",
                                                                style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                                                color = MaterialTheme.colorScheme.error,
                                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                            )
                                                        }
                                                    } else {
                                                        Button(
                                                            onClick = {
                                                                firebaseManager.blockNumber(contact.phoneNumber)
                                                                Toast.makeText(context, "Blocked ${contact.name}", Toast.LENGTH_SHORT).show()
                                                            },
                                                            colors = ButtonDefaults.buttonColors(
                                                                containerColor = MaterialTheme.colorScheme.error
                                                            ),
                                                            shape = RoundedCornerShape(8.dp),
                                                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                                            modifier = Modifier.height(32.dp)
                                                        ) {
                                                            Text("Block", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color.White)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        2 -> {
                            // Manual Input Tab
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(vertical = 12.dp)
                            ) {
                                Text(
                                    text = "Enter any phone number to block. Calls from this number will be rejected automatically.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Spacer(modifier = Modifier.height(16.dp))
                                OutlinedTextField(
                                    value = manualNumberInput,
                                    onValueChange = { manualNumberInput = it },
                                    label = { Text("Phone Number") },
                                    placeholder = { Text("+1234567890") },
                                    leadingIcon = {
                                        Icon(Icons.Default.Phone, contentDescription = null)
                                    },
                                    singleLine = true,
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(modifier = Modifier.height(20.dp))
                                Button(
                                    onClick = {
                                        val clean = manualNumberInput.trim()
                                        if (clean.isNotBlank()) {
                                            firebaseManager.blockNumber(clean)
                                            Toast.makeText(context, "Blocked $clean", Toast.LENGTH_SHORT).show()
                                            onDismiss()
                                        }
                                    },
                                    enabled = manualNumberInput.isNotBlank(),
                                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                                    shape = RoundedCornerShape(12.dp),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                ) {
                                    Icon(Icons.Default.Block, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text("Block This Number", fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatWallpaperMiniPreview(
    config: com.example.util.WallpaperConfig,
    wallpaperManager: com.example.util.ChatWallpaperManager
) {
    val customBitmap = remember(config) {
        if (config.type == com.example.util.WallpaperType.CUSTOM) {
            wallpaperManager.getCustomWallpaperBitmap()
        } else null
    }
    val preset = remember(config) {
        if (config.type == com.example.util.WallpaperType.PRESET) {
            com.example.util.ChatWallpaperManager.PRESETS.find { it.id == config.presetId }
        } else null
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(115.dp)
            .clip(RoundedCornerShape(14.dp))
            .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.25f), RoundedCornerShape(14.dp))
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            val isDark = com.example.ui.theme.LocalIsDarkTheme.current
            val defaultPreviewBg = if (isDark) Color(0xFF0B141A) else Color(0xFFEFEAE2)
            when (config.type) {
                com.example.util.WallpaperType.CUSTOM -> {
                    if (customBitmap != null) {
                        Image(
                            bitmap = customBitmap.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = config.dimAlpha))
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(defaultPreviewBg)
                        )
                    }
                }
                com.example.util.WallpaperType.PRESET -> {
                    if (preset != null) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(androidx.compose.ui.graphics.Brush.verticalGradient(preset.gradientColors))
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(defaultPreviewBg)
                        )
                    }
                }
                com.example.util.WallpaperType.DEFAULT -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(defaultPreviewBg)
                    )
                }
            }

            // Sample chat bubbles
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                // Incoming bubble
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (isDark) Color(0xFF202C33) else Color.White,
                    shadowElevation = if (isDark) 0.dp else 1.dp,
                    modifier = Modifier.wrapContentWidth()
                ) {
                    Text(
                        text = "Hey! How does the new theme look? 👋",
                        color = if (isDark) Color.White else Color(0xFF111B21),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }

                // Outgoing bubble
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = GreenCall,
                    modifier = Modifier
                        .wrapContentWidth()
                        .align(Alignment.End)
                ) {
                    Text(
                        text = "Looks fantastic and clean! 🚀",
                        color = Color.White,
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }
        }
    }
}

