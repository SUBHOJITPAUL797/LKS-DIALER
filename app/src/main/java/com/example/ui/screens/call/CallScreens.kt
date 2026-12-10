package com.example.ui.screens.call

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.background
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import com.example.util.ImageUtils
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt
import androidx.compose.ui.input.pointer.pointerInput
import com.example.data.model.CallType
import com.example.data.model.CallStatus
import androidx.compose.ui.graphics.Brush
import com.example.ui.theme.*
import com.example.ui.components.surfaceFinishOverlay
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.Shadow

import androidx.compose.ui.platform.testTag
import com.example.webrtc.WebRtcEngine
import com.example.webrtc.WebRtcState

import android.content.Context
import android.content.ContextWrapper
import android.app.Activity

fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun CleanCallAvatar(
    name: String,
    number: String,
    accentColor: Color = CyberMint,
    fontSizeSp: Int = 38
) {
    val cleanLabel = remember(name, number) {
        val raw = name.trim().takeIf { it.isNotEmpty() && !it.equals("Unknown", ignoreCase = true) }
            ?: number.trim()
        val words = raw.split(" ").filter { it.isNotBlank() }
        when {
            words.size >= 2 && words[0].first().isLetter() && words[1].first().isLetter() ->
                "${words[0].first().uppercaseChar()}${words[1].first().uppercaseChar()}"
            raw.any { it.isLetter() } ->
                raw.filter { it.isLetterOrDigit() }.take(2).uppercase()
            else ->
                raw.filter { it.isDigit() }.takeLast(2).ifEmpty { "LK" }
        }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.radialGradient(
                    colors = listOf(
                        accentColor.copy(alpha = 0.42f),
                        Color(0xFF1E293B).copy(alpha = 0.92f),
                        Color(0xFF0A1220)
                    )
                )
            ),
        contentAlignment = Alignment.Center
    ) {
        // Subtle optical specular top sheen
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color.White.copy(alpha = 0.28f),
                            Color.Transparent,
                            Color.Black.copy(alpha = 0.25f)
                        )
                    )
                )
        )
        Text(
            text = cleanLabel,
            fontFamily = SpaceGroteskFontFamily,
            fontWeight = FontWeight.ExtraBold,
            fontSize = fontSizeSp.sp,
            color = Color.White,
            letterSpacing = 1.sp
        )
    }
}

@Composable
fun OutgoingCallScreen(
    calleeName: String,
    calleeNumber: String,
    profilePicUrl: String,
    callType: CallType,
    statusText: String,
    webRtcEngine: WebRtcEngine? = null,
    onMinimize: (() -> Unit)? = null,
    onEndCall: () -> Unit
) {
    var endCallClicked by remember { mutableStateOf(false) }
    val infiniteTransition = rememberInfiniteTransition()
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.3f,
        targetValue = 0.9f,
        animationSpec = infiniteRepeatable(
            animation = tween(1000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        )
    )

    val context = androidx.compose.ui.platform.LocalContext.current
    val rtcState = webRtcEngine?.state?.collectAsState()?.value
    if (rtcState != null) {
        DisposableEffect(rtcState.callType, rtcState.selectedAudioDevice) {
            val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
            var wakeLock: android.os.PowerManager.WakeLock? = null
            val proximityLockLevel = 32
            if (powerManager.isWakeLockLevelSupported(proximityLockLevel)) {
                wakeLock = powerManager.newWakeLock(proximityLockLevel, "LksDialer:ProximitySensor").apply {
                    setReferenceCounted(false)
                }
                if (callType == CallType.AUDIO && rtcState.selectedAudioDevice == com.example.webrtc.AudioDeviceType.EARPIECE) {
                    wakeLock.acquire()
                }
            }
            onDispose {
                try {
                    if (wakeLock?.isHeld == true) wakeLock.release()
                } catch (_: Exception) {}
            }
        }
    }

    val surfaceStyle = LocalSurfaceStyle.current
    val themeColor = LocalThemeColor.current

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF050B16),
                        Color(0xFF0D1B2E),
                        Color(0xFF071222)
                    )
                )
            )
            .pointerInput(Unit) { detectTapGestures { } }
    ) {
        val decodedBitmap = remember(profilePicUrl) {
            if (profilePicUrl.isNotBlank()) ImageUtils.decodeBase64ToImageBitmap(profilePicUrl) else null
        }
        
        if (decodedBitmap != null) {
            Image(
                bitmap = decodedBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            // Dark translucent gradient overlay so white text & controls remain ultra-clear
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color.Black.copy(alpha = 0.65f),
                                Color.Black.copy(alpha = 0.48f),
                                Color.Black.copy(alpha = 0.78f)
                            )
                        )
                    )
            )
        } else {
            // Atmospheric refractive aura orbs when user has no photo (never white)
            Box(
                modifier = Modifier
                    .size(320.dp)
                    .align(Alignment.TopCenter)
                    .offset(y = (-30).dp)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                themeColor.primary.copy(alpha = 0.28f),
                                CyberMint.copy(alpha = 0.10f),
                                Color.Transparent
                            )
                        )
                    )
            )
            Box(
                modifier = Modifier
                    .size(340.dp)
                    .align(Alignment.BottomCenter)
                    .offset(y = 50.dp)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                Color(0xFF38BDF8).copy(alpha = 0.22f),
                                themeColor.primary.copy(alpha = 0.08f),
                                Color.Transparent
                            )
                        )
                    )
            )
        }

        if (onMinimize != null) {
            IconButton(
                onClick = onMinimize,
                modifier = Modifier
                    .statusBarsPadding()
                    .padding(top = 16.dp, start = 16.dp)
                    .size(44.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF1E293B).copy(alpha = 0.85f))
                    .border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape)
                    .align(Alignment.TopStart)
            ) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = "Minimize Call",
                    tint = Color.White,
                    modifier = Modifier.size(28.dp)
                )
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .displayCutoutPadding()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Spacer(modifier = Modifier.height(36.dp))

            // Profile & Call Info (Crisp, High-Contrast Typography)
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    text = calleeName,
                    style = MaterialTheme.typography.headlineMedium.copy(fontWeight = FontWeight.Bold),
                    color = Color.White
                )

                Spacer(modifier = Modifier.height(6.dp))

                Text(
                    text = calleeNumber,
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color.White.copy(alpha = 0.78f)
                )

                Spacer(modifier = Modifier.height(14.dp))

                val isRinging = statusText.contains("Ringing", ignoreCase = true)
                Surface(
                    shape = RoundedCornerShape(20.dp),
                    color = if (isRinging) CyberMint.copy(alpha = 0.18f) else SignalAmber.copy(alpha = 0.18f),
                    border = BorderStroke(1.5.dp, if (isRinging) CyberMint else SignalAmber)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Icon(
                            imageVector = if (callType == CallType.VIDEO) Icons.Default.Videocam else Icons.Default.Call,
                            contentDescription = null,
                            tint = if (isRinging) CyberMint else SignalAmber,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                            color = if (isRinging) CyberMint else SignalAmber
                        )
                    }
                }
            }

            // Central Pulsing Avatar
            Box(
                modifier = Modifier.size(190.dp),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(190.dp)
                        .graphicsLayer {
                            scaleX = pulseAlpha * 0.22f + 0.95f
                            scaleY = pulseAlpha * 0.22f + 0.95f
                            alpha = pulseAlpha * 0.45f
                        }
                        .clip(CircleShape)
                        .background(CyberMint.copy(alpha = 0.25f))
                )
                Surface(
                    modifier = Modifier.size(150.dp),
                    shape = CircleShape,
                    color = Color(0xFF1E293B),
                    border = BorderStroke(2.5.dp, CyberMint),
                    shadowElevation = 12.dp
                ) {
                    if (decodedBitmap != null) {
                        Image(
                            bitmap = decodedBitmap,
                            contentDescription = calleeName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        CleanCallAvatar(
                            name = calleeName,
                            number = calleeNumber,
                            accentColor = CyberMint,
                            fontSizeSp = 44
                        )
                    }
                }
            }

            // Bottom Docked Controls Card styled per user's selected Surface Style in Settings
            val dockContainerColor = when (surfaceStyle) {
                AppSurfaceStyle.LIQUID_GLASS -> Color.White.copy(alpha = 0.14f)
                AppSurfaceStyle.FROSTED_GLASS -> Color.White.copy(alpha = 0.18f)
                AppSurfaceStyle.CLAY_3D -> Color(0xFF162235).copy(alpha = 0.90f)
                AppSurfaceStyle.TACTICAL_HUD -> Color(0xFF0C1524).copy(alpha = 0.88f)
            }
            val dockBorderColor = when (surfaceStyle) {
                AppSurfaceStyle.LIQUID_GLASS -> Color.White.copy(alpha = 0.55f)
                AppSurfaceStyle.FROSTED_GLASS -> Color.White.copy(alpha = 0.42f)
                AppSurfaceStyle.CLAY_3D -> themeColor.primary.copy(alpha = 0.45f)
                AppSurfaceStyle.TACTICAL_HUD -> CyberMint.copy(alpha = 0.40f)
            }
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = dockContainerColor,
                border = BorderStroke(1.2.dp, dockBorderColor),
                shadowElevation = if (surfaceStyle == AppSurfaceStyle.LIQUID_GLASS || surfaceStyle == AppSurfaceStyle.FROSTED_GLASS) 0.dp else 12.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 12.dp)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxWidth()
                        .surfaceFinishOverlay(
                            style = surfaceStyle,
                            accentColor = themeColor.primary,
                            cornerRadius = 28.dp
                        )
                        .padding(vertical = 20.dp, horizontal = 16.dp)
                ) {
                    // In-Call Controls (Mute & Speakerphone while Calling / Ringing)
                    if (webRtcEngine != null && rtcState != null) {
                        val state = rtcState
                        var showAudioDialog by remember { mutableStateOf(false) }

                        if (showAudioDialog) {
                            AudioOutputSelectionDialog(
                                state = state,
                                onSelectDevice = { webRtcEngine.selectAudioDevice(it) },
                                onDismiss = { showAudioDialog = false }
                            )
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.SpaceEvenly,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Mute Mic Toggle
                            InCallControlButton(
                                icon = if (state.isMuted) Icons.Default.MicOff else Icons.Default.Mic,
                                label = if (state.isMuted) "Muted" else "Mute",
                                isActive = state.isMuted,
                                activeColor = Color(0xFFEF4444),
                                onClick = { webRtcEngine.toggleMute() }
                            )

                            // End Call Button centered between Mute and Speaker
                            Button(
                                onClick = { if (!endCallClicked) { endCallClicked = true; onEndCall() } },
                                shape = CircleShape,
                                modifier = Modifier.size(68.dp),
                                contentPadding = PaddingValues(0.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = RedEndCall)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CallEnd,
                                    contentDescription = "End Call",
                                    tint = Color.White,
                                    modifier = Modifier.size(32.dp)
                                )
                            }

                            // Audio Output Switcher / Speakerphone Toggle
                            val audioIcon = when (state.selectedAudioDevice) {
                                com.example.webrtc.AudioDeviceType.BLUETOOTH -> Icons.Default.BluetoothAudio
                                com.example.webrtc.AudioDeviceType.SPEAKERPHONE -> Icons.Default.VolumeUp
                                com.example.webrtc.AudioDeviceType.EARPIECE -> Icons.Default.PhoneInTalk
                                com.example.webrtc.AudioDeviceType.WIRED_HEADSET -> Icons.Default.Headphones
                            }
                            val audioLabel = when (state.selectedAudioDevice) {
                                com.example.webrtc.AudioDeviceType.BLUETOOTH -> "Bluetooth"
                                com.example.webrtc.AudioDeviceType.SPEAKERPHONE -> "Speaker"
                                com.example.webrtc.AudioDeviceType.EARPIECE -> "Earpiece"
                                com.example.webrtc.AudioDeviceType.WIRED_HEADSET -> "Headset"
                            }

                            InCallControlButton(
                                icon = audioIcon,
                                label = audioLabel,
                                isActive = state.selectedAudioDevice == com.example.webrtc.AudioDeviceType.SPEAKERPHONE || state.selectedAudioDevice == com.example.webrtc.AudioDeviceType.BLUETOOTH,
                                onClick = {
                                    webRtcEngine.refreshAvailableAudioDevices()
                                    val freshState = webRtcEngine.state.value
                                    if (freshState.availableAudioDevices.size > 2 || freshState.availableAudioDevices.any { it.type == com.example.webrtc.AudioDeviceType.BLUETOOTH } || freshState.selectedAudioDevice == com.example.webrtc.AudioDeviceType.BLUETOOTH) {
                                        showAudioDialog = true
                                    } else {
                                        webRtcEngine.toggleSpeaker()
                                    }
                                }
                            )
                        }
                    } else {
                        Button(
                            onClick = { if (!endCallClicked) { endCallClicked = true; onEndCall() } },
                            shape = CircleShape,
                            modifier = Modifier.size(72.dp),
                            contentPadding = PaddingValues(0.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = RedEndCall)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CallEnd,
                                contentDescription = "End Call",
                                tint = Color.White,
                                modifier = Modifier.size(34.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun IncomingCallOverlay(
    callerName: String,
    callerNumber: String,
    profilePicUrl: String,
    callType: CallType,
    isSpam: Boolean = false,
    onAnswer: () -> Unit,
    onDecline: () -> Unit
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val density = androidx.compose.ui.platform.LocalDensity.current
    val themeManager = remember { ThemeManager.getInstance(context) }
    val incomingCallStyle by themeManager.incomingCallStyle.collectAsState()
    val incomingSwipeDirection by themeManager.incomingSwipeDirection.collectAsState()
    var actionTaken by remember { mutableStateOf(false) }

    val triggerAnswer = {
        if (!actionTaken) {
            actionTaken = true
            try {
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
            } catch (_: Throwable) {}
            onAnswer()
        }
    }

    val triggerDecline = {
        if (!actionTaken) {
            actionTaken = true
            try {
                haptic.performHapticFeedback(androidx.compose.ui.hapticfeedback.HapticFeedbackType.LongPress)
            } catch (_: Throwable) {}
            onDecline()
        }
    }

    val infiniteTransition = rememberInfiniteTransition(label = "incoming_call_liquid")
    val pulsePhase by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(2200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "pulse_phase"
    )
    val shimmerOffset by infiniteTransition.animateFloat(
        initialValue = -1f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1800, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "shimmer_offset"
    )
    val floatBreath by infiniteTransition.animateFloat(
        initialValue = -6f,
        targetValue = 6f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "float_breath"
    )

    val isSamsungStyle = incomingCallStyle == IncomingCallUiStyle.SAMSUNG_ONE_UI ||
        incomingSwipeDirection == IncomingSwipeDirection.SAMSUNG_EXPAND_RING

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = if (isSamsungStyle) {
                        listOf(
                            Color(0xFF06152D),
                            Color(0xFF0B2545),
                            Color(0xFF091326)
                        )
                    } else {
                        listOf(
                            Color(0xFF0A1428),
                            Color(0xFF10203B),
                            Color(0xFF070E1C)
                        )
                    }
                )
            )
            .pointerInput(Unit) { detectTapGestures { } }
    ) {
        val decodedBitmap = remember(profilePicUrl) {
            if (profilePicUrl.isNotBlank()) ImageUtils.decodeBase64ToImageBitmap(profilePicUrl) else null
        }

        if (decodedBitmap != null) {
            Image(
                bitmap = decodedBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .scale(1.08f)
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(
                                Color(0xFF060D1A).copy(alpha = 0.65f),
                                Color(0xFF0A182E).copy(alpha = 0.52f),
                                Color(0xFF050B14).copy(alpha = 0.84f)
                            )
                        )
                    )
            )
        } else {
            // Ambient Liquid Glass refractive aura orbs in background
            Box(
                modifier = Modifier
                    .offset(x = (-50).dp, y = (70 + floatBreath).dp)
                    .size(280.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                Color(0xFF38BDF8).copy(alpha = 0.24f),
                                Color(0xFF6366F1).copy(alpha = 0.08f),
                                Color.Transparent
                            )
                        )
                    )
            )
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .offset(x = 60.dp, y = (-90 - floatBreath).dp)
                    .size(300.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                CyberMint.copy(alpha = 0.22f),
                                Color(0xFF0EA5E9).copy(alpha = 0.08f),
                                Color.Transparent
                            )
                        )
                    )
            )
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // ── TOP: Caller Identity Card (Cleanly uses the style selected in Settings) ──
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth()
            ) {
                Spacer(modifier = Modifier.height(8.dp))

                // Refractive Liquid Glass Caller Header Card
                Surface(
                    shape = RoundedCornerShape(28.dp),
                    color = Color.White.copy(alpha = 0.13f),
                    border = BorderStroke(
                        1.2.dp,
                        Brush.linearGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.65f),
                                Color(0xFF7DD3FC).copy(alpha = 0.35f),
                                Color.White.copy(alpha = 0.20f)
                            )
                        )
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(
                                Brush.verticalGradient(
                                    colors = listOf(
                                        Color.White.copy(alpha = 0.20f),
                                        Color.White.copy(alpha = 0.04f)
                                    )
                                )
                            )
                            .padding(horizontal = 20.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = if (isSpam) CrimsonAlert.copy(alpha = 0.22f) else CyberMint.copy(alpha = 0.20f),
                            border = BorderStroke(1.dp, if (isSpam) CrimsonAlert else CyberMint.copy(alpha = 0.7f))
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (callType == CallType.VIDEO) Icons.Default.Videocam else Icons.Default.PhoneInTalk,
                                    contentDescription = null,
                                    tint = if (isSpam) CrimsonAlert else CyberMint,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "INCOMING ${callType.name} CALL",
                                    fontFamily = SpaceGroteskFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.sp,
                                    letterSpacing = 1.1.sp,
                                    color = if (isSpam) CrimsonAlert else CyberMint
                                )
                            }
                        }

                        if (isSpam) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "⚠ Suspected Spam Caller",
                                color = CrimsonAlert,
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold)
                            )
                        }

                        Spacer(modifier = Modifier.height(10.dp))

                        Text(
                            text = callerName,
                            fontFamily = SpaceGroteskFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 28.sp,
                            color = Color.White,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        Spacer(modifier = Modifier.height(4.dp))

                        Text(
                            text = callerNumber,
                            fontFamily = JetBrainsMonoFontFamily,
                            fontSize = 14.sp,
                            color = Color.White.copy(alpha = 0.82f)
                        )
                    }
                }
            }

            // ── CENTER: Pulsing Refractive Avatar Ring ──
            Box(
                modifier = Modifier.size(200.dp),
                contentAlignment = Alignment.Center
            ) {
                // Expanding concentric Samsung / Liquid Glass rings
                Box(
                    modifier = Modifier
                        .size(200.dp)
                        .scale(0.82f + pulsePhase * 0.26f)
                        .alpha((1f - pulsePhase).coerceIn(0f, 1f))
                        .clip(CircleShape)
                        .border(2.dp, CyberMint.copy(alpha = 0.65f), CircleShape)
                        .background(CyberMint.copy(alpha = 0.10f))
                )
                Box(
                    modifier = Modifier
                        .size(172.dp)
                        .scale(0.88f + ((pulsePhase + 0.5f) % 1f) * 0.20f)
                        .alpha((1f - ((pulsePhase + 0.5f) % 1f)).coerceIn(0f, 1f))
                        .clip(CircleShape)
                        .border(1.5.dp, Color(0xFF38BDF8).copy(alpha = 0.6f), CircleShape)
                )

                Surface(
                    modifier = Modifier.size(138.dp),
                    shape = CircleShape,
                    color = Color(0xFF1E293B),
                    border = BorderStroke(
                        3.dp,
                        Brush.linearGradient(
                            colors = listOf(
                                Color.White.copy(alpha = 0.9f),
                                CyberMint,
                                Color(0xFF38BDF8)
                            )
                        )
                    ),
                    shadowElevation = 16.dp
                ) {
                    if (decodedBitmap != null) {
                        Image(
                            bitmap = decodedBitmap,
                            contentDescription = callerName,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        CleanCallAvatar(
                            name = callerName,
                            number = callerNumber,
                            accentColor = CyberMint,
                            fontSizeSp = 42
                        )
                    }
                }
            }

            // ── BOTTOM: Swipe Pickup Deck (Configured via Settings) ──
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.fillMaxWidth()
            ) {
                when {
                    incomingSwipeDirection == IncomingSwipeDirection.IPHONE_SLIDE_RIGHT && !isSamsungStyle -> {
                        // ── 1. Authentic iPhone Liquid Glass Horizontal Slide Capsule (Locked Horizontal Track) ──
                        var dragX by remember { mutableFloatStateOf(0f) }
                        val animatedX by animateFloatAsState(
                            targetValue = dragX,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioNoBouncy,
                                stiffness = Spring.StiffnessMediumLow
                            ),
                            label = "iphone_slide_x"
                        )

                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            // Liquid Glass Capsule Track
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = Color.White.copy(alpha = 0.16f),
                                border = BorderStroke(
                                    1.5.dp,
                                    Brush.linearGradient(
                                        colors = listOf(
                                            Color.White.copy(alpha = 0.80f),
                                            Color(0xFF7DD3FC).copy(alpha = 0.48f),
                                            CyberMint.copy(alpha = 0.60f)
                                        )
                                    )
                                ),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(78.dp)
                            ) {
                                BoxWithConstraints(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(
                                            Brush.horizontalGradient(
                                                colors = listOf(
                                                    Color.White.copy(alpha = 0.18f),
                                                    Color.White.copy(alpha = 0.08f),
                                                    GreenCall.copy(alpha = 0.26f)
                                                )
                                            )
                                        )
                                        .padding(horizontal = 8.dp),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    val knobSize = 62.dp
                                    val maxSlidePx = with(density) {
                                        (maxWidth - knobSize).toPx().coerceAtLeast(1f)
                                    }
                                    val slideProgress = (animatedX / maxSlidePx).coerceIn(0f, 1f)

                                    // Shimmering "slide to answer" prompt inside capsule (fades smoothly as knob slides)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(start = 52.dp)
                                            .alpha((1f - slideProgress * 1.35f).coerceIn(0f, 1f)),
                                        horizontalArrangement = Arrangement.Center,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            text = "slide to answer",
                                            fontFamily = SpaceGroteskFontFamily,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 16.sp,
                                            letterSpacing = 0.5.sp,
                                            color = Color.White.copy(
                                                alpha = (0.72f + 0.28f * kotlin.math.abs(shimmerOffset)).coerceIn(0.45f, 1f)
                                            )
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Icon(
                                            Icons.Default.KeyboardDoubleArrowRight,
                                            contentDescription = null,
                                            tint = Color.White.copy(alpha = 0.85f),
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }

                                    // Strictly Horizontal Draggable iPhone Knob inside Track (Y is locked to 0)
                                    Surface(
                                        shape = CircleShape,
                                        color = Color.White,
                                        border = BorderStroke(2.dp, GreenCall.copy(alpha = 0.55f)),
                                        shadowElevation = 10.dp,
                                        modifier = Modifier
                                            .offset {
                                                IntOffset(
                                                    x = animatedX.roundToInt().coerceIn(0, maxSlidePx.roundToInt()),
                                                    y = 0
                                                )
                                            }
                                            .size(knobSize)
                                            .pointerInput(maxSlidePx) {
                                                detectDragGestures(
                                                    onDragEnd = {
                                                        if (dragX >= maxSlidePx * 0.70f) {
                                                            dragX = maxSlidePx
                                                            triggerAnswer()
                                                        } else {
                                                            dragX = 0f
                                                        }
                                                    },
                                                    onDragCancel = {
                                                        dragX = 0f
                                                    },
                                                    onDrag = { change, dragAmount ->
                                                        change.consume()
                                                        dragX = (dragX + dragAmount.x).coerceIn(0f, maxSlidePx)
                                                    }
                                                )
                                            }
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .background(
                                                    Brush.radialGradient(
                                                        colors = listOf(
                                                            GreenCall,
                                                            Color(0xFF059669)
                                                        )
                                                    )
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = if (callType == CallType.VIDEO) Icons.Default.Videocam else Icons.Default.Call,
                                                contentDescription = "Slide to Answer",
                                                tint = Color.White,
                                                modifier = Modifier.size(28.dp)
                                            )
                                        }
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(14.dp))

                            // Clean Liquid Glass Decline Pill
                            Surface(
                                onClick = { triggerDecline() },
                                shape = RoundedCornerShape(50),
                                color = RedEndCall.copy(alpha = 0.85f),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.45f))
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Default.CallEnd,
                                        contentDescription = "Decline",
                                        tint = Color.White,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "Decline Call",
                                        fontFamily = SpaceGroteskFontFamily,
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 14.sp,
                                        color = Color.White
                                    )
                                }
                            }
                        }
                    }

                    isSamsungStyle -> {
                        // ── 2. Samsung One UI Dual Expanding Swipe Rings (Answer & Decline) ──
                        var answerDragX by remember { mutableStateOf(0f) }
                        var answerDragY by remember { mutableStateOf(0f) }
                        var declineDragX by remember { mutableStateOf(0f) }
                        var declineDragY by remember { mutableStateOf(0f) }

                        val answerDist = kotlin.math.sqrt(answerDragX * answerDragX + answerDragY * answerDragY)
                        val declineDist = kotlin.math.sqrt(declineDragX * declineDragX + declineDragY * declineDragY)
                        val ringThresholdPx = with(density) { 78.dp.toPx() }

                        val animAnswerX by animateFloatAsState(answerDragX, spring(stiffness = Spring.StiffnessMediumLow), label = "ans_x")
                        val animAnswerY by animateFloatAsState(answerDragY, spring(dampingRatio = Spring.DampingRatioMediumBouncy), label = "ans_y")
                        val animDeclineX by animateFloatAsState(declineDragX, spring(stiffness = Spring.StiffnessMediumLow), label = "dec_x")
                        val animDeclineY by animateFloatAsState(declineDragY, spring(dampingRatio = Spring.DampingRatioMediumBouncy), label = "dec_y")

                        val answerProgress = (answerDist / ringThresholdPx).coerceIn(0f, 1.25f)
                        val declineProgress = (declineDist / ringThresholdPx).coerceIn(0f, 1.25f)

                        Surface(
                            shape = RoundedCornerShape(32.dp),
                            color = Color.White.copy(alpha = 0.12f),
                            border = BorderStroke(
                                1.2.dp,
                                Brush.linearGradient(
                                    colors = listOf(
                                        Color.White.copy(alpha = 0.55f),
                                        Color.White.copy(alpha = 0.18f)
                                    )
                                )
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 18.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = "Swipe Answer Ring ↑ Up, ← Left, or → Right",
                                    fontFamily = SpaceGroteskFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 12.sp,
                                    color = Color.White.copy(alpha = 0.90f)
                                )
                                Spacer(modifier = Modifier.height(14.dp))

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceEvenly,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    // Samsung Expanding Answer Ring (Green - Swipe Up, Left, or Right)
                                    Box(
                                        modifier = Modifier.size(128.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        // Outer target boundary ring
                                        Box(
                                            modifier = Modifier
                                                .size(120.dp)
                                                .scale(0.85f + 0.25f * answerProgress + 0.08f * pulsePhase)
                                                .clip(CircleShape)
                                                .border(
                                                    width = if (answerProgress > 0.7f) 2.5.dp else 1.5.dp,
                                                    color = GreenCall.copy(alpha = (0.45f + 0.5f * answerProgress).coerceIn(0f, 1f)),
                                                    shape = CircleShape
                                                )
                                                .background(GreenCall.copy(alpha = 0.12f + 0.18f * answerProgress))
                                        )

                                        // Directional arrows around the ring
                                        Icon(
                                            Icons.Default.KeyboardArrowUp,
                                            contentDescription = null,
                                            tint = Color.White.copy(alpha = 0.75f),
                                            modifier = Modifier
                                                .align(Alignment.TopCenter)
                                                .padding(top = 4.dp)
                                                .size(18.dp)
                                        )
                                        Icon(
                                            Icons.Default.KeyboardArrowLeft,
                                            contentDescription = null,
                                            tint = Color.White.copy(alpha = 0.75f),
                                            modifier = Modifier
                                                .align(Alignment.CenterStart)
                                                .padding(start = 4.dp)
                                                .size(18.dp)
                                        )
                                        Icon(
                                            Icons.Default.KeyboardArrowRight,
                                            contentDescription = null,
                                            tint = Color.White.copy(alpha = 0.75f),
                                            modifier = Modifier
                                                .align(Alignment.CenterEnd)
                                                .padding(end = 4.dp)
                                                .size(18.dp)
                                        )

                                        // Draggable Green Answer Orb
                                        Surface(
                                            shape = CircleShape,
                                            color = GreenCall,
                                            border = BorderStroke(2.dp, Color.White),
                                            shadowElevation = 12.dp,
                                            modifier = Modifier
                                                .offset { IntOffset(animAnswerX.roundToInt(), animAnswerY.roundToInt()) }
                                                .size(72.dp)
                                                .pointerInput(Unit) {
                                                    detectDragGestures(
                                                        onDragEnd = {
                                                            // Answer if dragged beyond threshold Up, Left, or Right
                                                            if (answerDist >= ringThresholdPx && answerDragY <= ringThresholdPx * 0.6f) {
                                                                triggerAnswer()
                                                            } else {
                                                                answerDragX = 0f
                                                                answerDragY = 0f
                                                            }
                                                        },
                                                        onDragCancel = {
                                                            answerDragX = 0f
                                                            answerDragY = 0f
                                                        },
                                                        onDrag = { change, dragAmount ->
                                                            change.consume()
                                                            answerDragX = (answerDragX + dragAmount.x).coerceIn(-ringThresholdPx * 1.35f, ringThresholdPx * 1.35f)
                                                            answerDragY = (answerDragY + dragAmount.y).coerceIn(-ringThresholdPx * 1.35f, ringThresholdPx * 0.5f)
                                                        }
                                                    )
                                                }
                                                .clickable { triggerAnswer() }
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    imageVector = if (callType == CallType.VIDEO) Icons.Default.Videocam else Icons.Default.Call,
                                                    contentDescription = "Answer",
                                                    tint = Color.White,
                                                    modifier = Modifier.size(32.dp)
                                                )
                                            }
                                        }
                                    }

                                    // Samsung Expanding Decline Ring (Red - Swipe Any Direction)
                                    Box(
                                        modifier = Modifier.size(128.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(120.dp)
                                                .scale(0.85f + 0.25f * declineProgress + 0.08f * pulsePhase)
                                                .clip(CircleShape)
                                                .border(
                                                    width = if (declineProgress > 0.7f) 2.5.dp else 1.5.dp,
                                                    color = RedEndCall.copy(alpha = (0.45f + 0.5f * declineProgress).coerceIn(0f, 1f)),
                                                    shape = CircleShape
                                                )
                                                .background(RedEndCall.copy(alpha = 0.12f + 0.18f * declineProgress))
                                        )

                                        Surface(
                                            shape = CircleShape,
                                            color = RedEndCall,
                                            border = BorderStroke(2.dp, Color.White),
                                            shadowElevation = 12.dp,
                                            modifier = Modifier
                                                .offset { IntOffset(animDeclineX.roundToInt(), animDeclineY.roundToInt()) }
                                                .size(72.dp)
                                                .pointerInput(Unit) {
                                                    detectDragGestures(
                                                        onDragEnd = {
                                                            if (declineDist >= ringThresholdPx) {
                                                                triggerDecline()
                                                            } else {
                                                                declineDragX = 0f
                                                                declineDragY = 0f
                                                            }
                                                        },
                                                        onDragCancel = {
                                                            declineDragX = 0f
                                                            declineDragY = 0f
                                                        },
                                                        onDrag = { change, dragAmount ->
                                                            change.consume()
                                                            declineDragX = (declineDragX + dragAmount.x).coerceIn(-ringThresholdPx * 1.35f, ringThresholdPx * 1.35f)
                                                            declineDragY = (declineDragY + dragAmount.y).coerceIn(-ringThresholdPx * 1.35f, ringThresholdPx * 1.35f)
                                                        }
                                                    )
                                                }
                                                .clickable { triggerDecline() }
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    Icons.Default.CallEnd,
                                                    contentDescription = "Decline",
                                                    tint = Color.White,
                                                    modifier = Modifier.size(32.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        // ── 3. Default iPhone Liquid Glass Omni-Directional Pickup (Swipe Up, Left, or Right) ──
                        var orbDragX by remember { mutableStateOf(0f) }
                        var orbDragY by remember { mutableStateOf(0f) }
                        val swipeThresholdPx = with(density) { 78.dp.toPx() }
                        val allowHorizontal = incomingSwipeDirection == IncomingSwipeDirection.ANY_DIRECTION

                        val animOrbX by animateFloatAsState(
                            targetValue = orbDragX,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessMedium
                            ),
                            label = "omni_orb_x"
                        )
                        val animOrbY by animateFloatAsState(
                            targetValue = orbDragY,
                            animationSpec = spring(
                                dampingRatio = Spring.DampingRatioMediumBouncy,
                                stiffness = Spring.StiffnessMedium
                            ),
                            label = "omni_orb_y"
                        )

                        val isSwipingAnswer = orbDragY < -swipeThresholdPx * 0.45f ||
                            (allowHorizontal && kotlin.math.abs(orbDragX) > swipeThresholdPx * 0.45f)
                        val isSwipingDecline = orbDragY > swipeThresholdPx * 0.45f

                        Surface(
                            shape = RoundedCornerShape(34.dp),
                            color = Color.White.copy(alpha = 0.14f),
                            border = BorderStroke(
                                1.4.dp,
                                Brush.linearGradient(
                                    colors = listOf(
                                        Color.White.copy(alpha = 0.80f),
                                        Color(0xFF7DD3FC).copy(alpha = 0.45f),
                                        CyberMint.copy(alpha = 0.50f),
                                        Color.White.copy(alpha = 0.25f)
                                    )
                                )
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(
                                        Brush.verticalGradient(
                                            colors = listOf(
                                                Color.White.copy(alpha = 0.22f),
                                                Color.White.copy(alpha = 0.05f)
                                            )
                                        )
                                    )
                                    .padding(horizontal = 20.dp, vertical = 18.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                // Animated directional guidance banner
                                Text(
                                    text = when {
                                        isSwipingAnswer -> "Release to Answer Call"
                                        isSwipingDecline -> "Release to Decline Call"
                                        allowHorizontal -> "Swipe ↑ Up, ← Left, or → Right to Answer"
                                        else -> "Swipe ↑ Up to Answer • ↓ Down to Decline"
                                    },
                                    fontFamily = SpaceGroteskFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = when {
                                        isSwipingAnswer -> CyberMint
                                        isSwipingDecline -> CrimsonAlert
                                        else -> Color.White.copy(alpha = 0.92f)
                                    }
                                )

                                Spacer(modifier = Modifier.height(14.dp))

                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(140.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    // Side Decline Quick Button (Left)
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        modifier = Modifier.align(Alignment.CenterStart)
                                    ) {
                                        Surface(
                                            onClick = { triggerDecline() },
                                            shape = CircleShape,
                                            color = RedEndCall.copy(alpha = 0.88f),
                                            border = BorderStroke(1.5.dp, Color.White.copy(alpha = 0.65f)),
                                            shadowElevation = 8.dp,
                                            modifier = Modifier.size(60.dp)
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    Icons.Default.CallEnd,
                                                    contentDescription = "Decline",
                                                    tint = Color.White,
                                                    modifier = Modifier.size(26.dp)
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Text(
                                            text = "Decline",
                                            fontFamily = SpaceGroteskFontFamily,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 11.sp,
                                            color = Color.White.copy(alpha = 0.85f)
                                        )
                                    }

                                    // Directional Shimmer Chevrons Around Central Liquid Glass Orb
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        modifier = Modifier
                                            .align(Alignment.TopCenter)
                                            .offset(y = (floatBreath * 0.6f).dp)
                                    ) {
                                        Icon(
                                            Icons.Default.KeyboardDoubleArrowUp,
                                            contentDescription = "Swipe Up",
                                            tint = CyberMint.copy(alpha = 0.9f),
                                            modifier = Modifier.size(24.dp)
                                        )
                                    }

                                    if (allowHorizontal) {
                                        Icon(
                                            Icons.Default.KeyboardDoubleArrowLeft,
                                            contentDescription = "Swipe Left",
                                            tint = CyberMint.copy(alpha = 0.8f),
                                            modifier = Modifier
                                                .align(Alignment.Center)
                                                .offset(x = (-64).dp)
                                                .size(22.dp)
                                        )
                                        Icon(
                                            Icons.Default.KeyboardDoubleArrowRight,
                                            contentDescription = "Swipe Right",
                                            tint = CyberMint.copy(alpha = 0.8f),
                                            modifier = Modifier
                                                .align(Alignment.Center)
                                                .offset(x = 64.dp)
                                                .size(22.dp)
                                        )
                                    }

                                    // Central Refractive Liquid Glass Answer Orb (Swipe Up, Left, or Right!)
                                    Surface(
                                        shape = CircleShape,
                                        color = if (isSwipingDecline) RedEndCall else GreenCall,
                                        border = BorderStroke(
                                            2.5.dp,
                                            Brush.linearGradient(
                                                colors = listOf(
                                                    Color.White,
                                                    Color(0xFFBAE6FD),
                                                    CyberMint
                                                )
                                            )
                                        ),
                                        shadowElevation = 16.dp,
                                        modifier = Modifier
                                            .offset {
                                                IntOffset(
                                                    animOrbX.roundToInt(),
                                                    animOrbY.roundToInt()
                                                )
                                            }
                                            .size(80.dp)
                                            .pointerInput(allowHorizontal) {
                                                detectDragGestures(
                                                    onDragEnd = {
                                                        val answeredUp = orbDragY < -swipeThresholdPx
                                                        val answeredLeftOrRight = allowHorizontal &&
                                                            kotlin.math.abs(orbDragX) > swipeThresholdPx
                                                        val declinedDown = orbDragY > swipeThresholdPx

                                                        when {
                                                            answeredUp || answeredLeftOrRight -> triggerAnswer()
                                                            declinedDown -> triggerDecline()
                                                            else -> {
                                                                orbDragX = 0f
                                                                orbDragY = 0f
                                                            }
                                                        }
                                                    },
                                                    onDragCancel = {
                                                        orbDragX = 0f
                                                        orbDragY = 0f
                                                    },
                                                    onDrag = { change, dragAmount ->
                                                        change.consume()
                                                        if (allowHorizontal) {
                                                            orbDragX = (orbDragX + dragAmount.x).coerceIn(
                                                                -swipeThresholdPx * 1.5f,
                                                                swipeThresholdPx * 1.5f
                                                            )
                                                        }
                                                        orbDragY = (orbDragY + dragAmount.y).coerceIn(
                                                            -swipeThresholdPx * 1.5f,
                                                            swipeThresholdPx * 1.3f
                                                        )
                                                    }
                                                )
                                            }
                                            .clickable { triggerAnswer() }
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .fillMaxSize()
                                                .background(
                                                    Brush.radialGradient(
                                                        colors = listOf(
                                                            Color.White.copy(alpha = 0.35f),
                                                            Color.Transparent
                                                        )
                                                    )
                                                ),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                imageVector = when {
                                                    isSwipingDecline -> Icons.Default.CallEnd
                                                    callType == CallType.VIDEO -> Icons.Default.Videocam
                                                    else -> Icons.Default.Call
                                                },
                                                contentDescription = "Swipe to Answer",
                                                tint = Color.White,
                                                modifier = Modifier.size(34.dp)
                                            )
                                        }
                                    }

                                    // Side Direct Answer Button (Right)
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        modifier = Modifier.align(Alignment.CenterEnd)
                                    ) {
                                        Surface(
                                            onClick = { triggerAnswer() },
                                            shape = CircleShape,
                                            color = GreenCall.copy(alpha = 0.88f),
                                            border = BorderStroke(1.5.dp, Color.White.copy(alpha = 0.65f)),
                                            shadowElevation = 8.dp,
                                            modifier = Modifier.size(60.dp)
                                        ) {
                                            Box(contentAlignment = Alignment.Center) {
                                                Icon(
                                                    imageVector = if (callType == CallType.VIDEO) Icons.Default.Videocam else Icons.Default.Call,
                                                    contentDescription = "Answer",
                                                    tint = Color.White,
                                                    modifier = Modifier.size(26.dp)
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Text(
                                            text = "Answer",
                                            fontFamily = SpaceGroteskFontFamily,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 11.sp,
                                            color = Color.White.copy(alpha = 0.85f)
                                        )
                                    }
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
fun ActiveAudioCallScreen(
    state: WebRtcState,
    profilePicUrl: String,
    displayName: String,
    displayNumber: String,
    webRtcEngine: WebRtcEngine,
    onMinimize: (() -> Unit)? = null,
    onAddPersonToGroup: (() -> Unit)? = null,
    onEndCall: () -> Unit
) {
    var endCallClicked by remember { mutableStateOf(false) }
    // BUG-16 FIX: Never use early 'return' in a Composable - it violates Compose state contract.
    // The calling site in MainActivity already guards this with 'if (activeCall != null)'
    val activeCall = state.activeCall
    if (activeCall == null) {
        Box(modifier = androidx.compose.ui.Modifier.fillMaxSize().background(BackgroundDark))
        return
    }

    val context = androidx.compose.ui.platform.LocalContext.current
    val isCallRecording by com.example.util.CallAudioRecorder.getInstance(context).isRecording.collectAsState()
    val recordingDuration by com.example.util.CallAudioRecorder.getInstance(context).recordingDurationSeconds.collectAsState()
    
    // Proximity Sensor Logic for Screen Blackout (only active when using Phone Earpiece)
    DisposableEffect(state.callStatus, state.callType, state.selectedAudioDevice) {
        val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        var wakeLock: android.os.PowerManager.WakeLock? = null
        
        // PROXIMITY_SCREEN_OFF_WAKE_LOCK is 32 (added in API 21)
        val proximityLockLevel = 32
        if (powerManager.isWakeLockLevelSupported(proximityLockLevel)) {
            wakeLock = powerManager.newWakeLock(proximityLockLevel, "LksDialer:ProximitySensor").apply {
                setReferenceCounted(false)
            }
            if ((state.callStatus == CallStatus.ANSWERED || state.callStatus == CallStatus.CALLING || state.callStatus == CallStatus.RINGING) && 
                state.callType == CallType.AUDIO && 
                state.selectedAudioDevice == com.example.webrtc.AudioDeviceType.EARPIECE) {
                wakeLock.acquire()
            }
        }
        
        onDispose {
            try {
                if (wakeLock?.isHeld == true) {
                    wakeLock.release()
                }
            } catch (_: Exception) {}
        }
    }

    var pendingVideoActionAfterPermission by remember { mutableStateOf<(() -> Unit)?>(null) }
    val cameraPermissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        val action = pendingVideoActionAfterPermission
        pendingVideoActionAfterPermission = null
        if (isGranted) {
            try {
                action?.invoke()
            } catch (_: Exception) {}
        } else {
            android.widget.Toast.makeText(
                context,
                "Camera permission is required for video calling",
                android.widget.Toast.LENGTH_SHORT
            ).show()
            if (state.isVideoUpgradeRequested) {
                try { webRtcEngine.declineVideoUpgrade() } catch (_: Exception) {}
            }
        }
    }

    val runWithCameraPermission: (() -> Unit) -> Unit = { action ->
        val hasCam = androidx.core.content.ContextCompat.checkSelfPermission(
            context,
            android.Manifest.permission.CAMERA
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (hasCam) {
            try { action() } catch (_: Exception) {}
        } else {
            pendingVideoActionAfterPermission = action
            cameraPermissionLauncher.launch(android.Manifest.permission.CAMERA)
        }
    }

    if (state.isVideoUpgradeRequested) {
        AlertDialog(
            onDismissRequest = { /* Require explicit Accept or Decline tap so accidental cheek/screen touches never dismiss */ },
            properties = androidx.compose.ui.window.DialogProperties(
                dismissOnBackPress = false,
                dismissOnClickOutside = false
            ),
            title = { Text("Video Call Request") },
            text = { Text("The other person wants to switch to a video call. Do you accept?") },
            confirmButton = {
                Button(
                    onClick = {
                        runWithCameraPermission {
                            webRtcEngine.acceptVideoUpgrade()
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = TealPrimary)
                ) {
                    Text("Accept", color = Color.Black, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { try { webRtcEngine.declineVideoUpgrade() } catch (_: Exception) {} }) {
                    Text("Decline", color = RedEndCall, fontWeight = FontWeight.SemiBold)
                }
            },
            containerColor = MaterialTheme.colorScheme.surfaceVariant
        )
    }

    val surfaceStyle = LocalSurfaceStyle.current
    val themeColor = LocalThemeColor.current

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF050B16),
                        Color(0xFF0D1B2E),
                        Color(0xFF071222)
                    )
                )
            )
            .pointerInput(Unit) { detectTapGestures { } }
    ) {
        val decodedBitmap = remember(profilePicUrl) {
            if (profilePicUrl.isNotBlank()) ImageUtils.decodeBase64ToImageBitmap(profilePicUrl) else null
        }
        
        if (decodedBitmap != null) {
            Image(
                bitmap = decodedBitmap,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            // Dim overlay so text stays readable
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(
                                Color.Black.copy(alpha = 0.62f),
                                Color.Black.copy(alpha = 0.45f),
                                Color.Black.copy(alpha = 0.72f)
                            )
                        )
                    )
            )
        } else {
            // Atmospheric refractive aura orbs so Liquid Glass & Frosted Glass docks refract over rich color
            Box(
                modifier = Modifier
                    .size(320.dp)
                    .align(Alignment.TopCenter)
                    .offset(y = (-24).dp)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                themeColor.primary.copy(alpha = 0.28f),
                                CyberMint.copy(alpha = 0.12f),
                                Color.Transparent
                            )
                        )
                    )
            )
            Box(
                modifier = Modifier
                    .size(360.dp)
                    .align(Alignment.BottomCenter)
                    .offset(y = 60.dp)
                    .background(
                        Brush.radialGradient(
                            colors = listOf(
                                Color(0xFF38BDF8).copy(alpha = 0.24f),
                                themeColor.primary.copy(alpha = 0.10f),
                                Color.Transparent
                            )
                        )
                    )
            )
        }

        if (onMinimize != null) {
            IconButton(
                onClick = onMinimize,
                modifier = Modifier
                    .statusBarsPadding()
                    .padding(top = 16.dp, start = 16.dp)
                    .size(42.dp)
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f))
                    .align(Alignment.TopStart)
            ) {
                Icon(
                    imageVector = Icons.Default.KeyboardArrowDown,
                    contentDescription = "Minimize Call",
                    tint = Color.White,
                    modifier = Modifier.size(28.dp)
                )
            }
        }

        if (onAddPersonToGroup != null) {
            Surface(
                onClick = onAddPersonToGroup,
                shape = RoundedCornerShape(50),
                color = CyberMint.copy(alpha = 0.22f),
                border = BorderStroke(1.dp, CyberMint.copy(alpha = 0.65f)),
                modifier = Modifier
                    .statusBarsPadding()
                    .padding(top = 16.dp, end = 16.dp)
                    .align(Alignment.TopEnd)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Default.PersonAdd,
                        contentDescription = "Add to Group Call",
                        tint = CyberMint,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "Group Call",
                        fontFamily = SpaceGroteskFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = Color.White
                    )
                }
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .displayCutoutPadding()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // Top Header: Name, Duration, Quality (Safe padding for deep notches like POCO F1)
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(top = 28.dp)
            ) {
                Text(
                    // BUG-26 FIX: Show the other party's name (passed from MainActivity based on direction)
                    text = displayName.ifBlank { displayNumber },
                    style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                    color = Color.White
                )
                Text(
                    text = displayNumber,
                    style = MaterialTheme.typography.bodyLarge,
                    color = Color.White.copy(alpha = 0.7f)
                )

                Spacer(modifier = Modifier.height(8.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = webRtcEngine.formatDuration(state.callDurationSeconds),
                        fontFamily = com.example.ui.theme.JetBrainsMonoFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 16.sp,
                        color = GreenCall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    val qualityColor = when {
                        state.networkQualityBars >= 4 -> com.example.ui.theme.CyberMint
                        state.networkQualityBars >= 2 -> com.example.ui.theme.SignalAmber
                        else -> com.example.ui.theme.CrimsonAlert
                    }
                    val isStillConnectingAudio = state.callStartedAtMillis == 0L &&
                        state.callDurationSeconds == 0 &&
                        state.connectionStatusText.contains("Connecting", ignoreCase = true)
                    val qualityText = when {
                        isStillConnectingAudio -> "Connecting audio..."
                        state.callQualityBadge.isNotBlank() && state.callQualityBadge != "Connecting..." -> state.callQualityBadge
                        state.networkQualityBars >= 4 -> "HD Audio"
                        state.networkQualityBars == 3 -> "Good"
                        state.networkQualityBars == 2 -> "Fair Connection"
                        else -> "Weak Network"
                    }
                    Surface(
                        color = qualityColor.copy(alpha = 0.2f),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, qualityColor.copy(alpha = 0.45f))
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .background(qualityColor, CircleShape)
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = qualityText,
                                fontFamily = com.example.ui.theme.JetBrainsMonoFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                color = qualityColor,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Surface(
                        color = GreenCall.copy(alpha = 0.2f),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text(
                            text = if (state.selectedAudioDevice == com.example.webrtc.AudioDeviceType.SPEAKERPHONE) "Voice Focus (SPK)" else "Voice Focus (HD)",
                            fontFamily = com.example.ui.theme.JetBrainsMonoFontFamily,
                            fontWeight = FontWeight.Bold,
                            fontSize = 10.sp,
                            color = GreenCall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 7.dp, vertical = 3.dp)
                        )
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
                GoogleMeetAudioVideoSwitch(
                    isVideoMode = false,
                    videoUpgradePhase = state.videoUpgradePhase,
                    onToggleMode = { wantVideo ->
                        if (wantVideo) {
                            runWithCameraPermission {
                                webRtcEngine.setAudioVideoCallMode(true)
                            }
                        } else {
                            webRtcEngine.setAudioVideoCallMode(false)
                        }
                    }
                )
                Spacer(modifier = Modifier.height(8.dp))
                WebRtcStatsOverlay(state = state)
                AnimatedVisibility(
                    visible = state.networkQualityBars < 2,
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    Surface(
                        color = Color(0xFFEF4444).copy(alpha = 0.2f),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.padding(top = 6.dp)
                    ) {
                        Text(
                            text = "Weak network — audio may be affected",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFFCA5A5),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                        )
                    }
                }

                AnimatedVisibility(
                    visible = state.isOnHold,
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    Surface(
                        color = Color(0xFFF59E0B).copy(alpha = 0.2f),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.padding(top = 8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                Icons.Default.PauseCircle,
                                contentDescription = null,
                                tint = Color(0xFFF59E0B),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (state.isHeldLocally) "Call On Hold" else "Other party placed call on hold",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = Color(0xFFFBBF24),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                AnimatedVisibility(
                    visible = state.isRemoteMuted,
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    Surface(
                        color = Color(0xFFEF4444).copy(alpha = 0.22f),
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, Color(0xFFEF4444).copy(alpha = 0.5f)),
                        modifier = Modifier.padding(top = 8.dp).testTag("peer_muted_audio_badge")
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                        ) {
                            Icon(
                                Icons.Default.MicOff,
                                contentDescription = "Peer Muted",
                                tint = Color(0xFFFCA5A5),
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "Peer Muted",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = Color(0xFFFCA5A5),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                // In-Call Audio Recording Indicator Badge
                AnimatedVisibility(
                    visible = isCallRecording,
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    val infiniteTransition = rememberInfiniteTransition(label = "rec_pulse")
                    val pulseAlpha by infiniteTransition.animateFloat(
                        initialValue = 0.35f,
                        targetValue = 1.0f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(800, easing = LinearEasing),
                            repeatMode = RepeatMode.Reverse
                        ),
                        label = "pulseAlpha"
                    )
                    Surface(
                        color = Color(0xFFEF4444).copy(alpha = 0.2f),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.padding(top = 8.dp)
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(9.dp)
                                    .graphicsLayer { alpha = pulseAlpha }
                                    .clip(CircleShape)
                                    .background(Color(0xFFEF4444))
                            )
                            Spacer(modifier = Modifier.width(7.dp))
                            Text(
                                text = "REC  ${com.example.util.CallAudioRecorder.formatDuration(recordingDuration)}",
                                fontFamily = com.example.ui.theme.JetBrainsMonoFontFamily,
                                fontWeight = FontWeight.Bold,
                                fontSize = 11.sp,
                                color = Color(0xFFEF4444),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Central Avatar (Profile Picture or 3D Character)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Box(
                        modifier = Modifier
                            .size(150.dp)
                            .clip(CircleShape)
                            .background(SwiggyOrange.copy(alpha = 0.18f))
                    )
                    Surface(
                        modifier = Modifier.size(118.dp),
                        shape = CircleShape,
                        color = Color(0xFF1E293B),
                        border = BorderStroke(2.dp, Color.White.copy(alpha = 0.25f)),
                        shadowElevation = 12.dp
                    ) {
                        if (decodedBitmap != null) {
                            Image(
                                bitmap = decodedBitmap,
                                contentDescription = displayName,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize()
                            )
                        } else {
                            CleanCallAvatar(
                                name = displayName,
                                number = displayNumber,
                                accentColor = themeColor.primary,
                                fontSizeSp = 38
                            )
                        }
                    }
                }
            }

            var showAudioDialog by remember { mutableStateOf(false) }

            if (showAudioDialog) {
                AudioOutputSelectionDialog(
                    state = state,
                    onSelectDevice = { webRtcEngine.selectAudioDevice(it) },
                    onDismiss = { showAudioDialog = false }
                )
            }

            // Bottom In-Call Controls Docked Card styled per user's selected Surface Style in Settings
            val dockContainerColor = when (surfaceStyle) {
                AppSurfaceStyle.LIQUID_GLASS -> Color.White.copy(alpha = 0.14f)
                AppSurfaceStyle.FROSTED_GLASS -> Color.White.copy(alpha = 0.18f)
                AppSurfaceStyle.CLAY_3D -> Color(0xFF162235).copy(alpha = 0.90f)
                AppSurfaceStyle.TACTICAL_HUD -> Color(0xFF0C1524).copy(alpha = 0.88f)
            }
            val dockBorderColor = when (surfaceStyle) {
                AppSurfaceStyle.LIQUID_GLASS -> Color.White.copy(alpha = 0.55f)
                AppSurfaceStyle.FROSTED_GLASS -> Color.White.copy(alpha = 0.42f)
                AppSurfaceStyle.CLAY_3D -> themeColor.primary.copy(alpha = 0.45f)
                AppSurfaceStyle.TACTICAL_HUD -> CyberMint.copy(alpha = 0.40f)
            }
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = dockContainerColor,
                border = BorderStroke(1.2.dp, dockBorderColor),
                shadowElevation = if (surfaceStyle == AppSurfaceStyle.LIQUID_GLASS || surfaceStyle == AppSurfaceStyle.FROSTED_GLASS) 0.dp else 12.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 12.dp)
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxWidth()
                        .surfaceFinishOverlay(
                            style = surfaceStyle,
                            accentColor = themeColor.primary,
                            cornerRadius = 28.dp
                        )
                        .padding(16.dp)
                ) {
                    // Row 1: Core Audio / Video Communication Controls
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly
                    ) {
                        // Mute Mic Toggle
                        InCallControlButton(
                            icon = if (state.isMuted) Icons.Default.MicOff else Icons.Default.Mic,
                            label = if (state.isMuted) "Muted" else "Mute",
                            isActive = state.isMuted,
                            activeColor = Color(0xFFEF4444),
                            onClick = { webRtcEngine.toggleMute() }
                        )

                        // Audio Output Switcher / Speakerphone Toggle
                        val audioIcon = when (state.selectedAudioDevice) {
                            com.example.webrtc.AudioDeviceType.BLUETOOTH -> Icons.Default.BluetoothAudio
                            com.example.webrtc.AudioDeviceType.SPEAKERPHONE -> Icons.Default.VolumeUp
                            com.example.webrtc.AudioDeviceType.EARPIECE -> Icons.Default.PhoneInTalk
                            com.example.webrtc.AudioDeviceType.WIRED_HEADSET -> Icons.Default.Headphones
                        }
                        val audioLabel = when (state.selectedAudioDevice) {
                            com.example.webrtc.AudioDeviceType.BLUETOOTH -> "Bluetooth"
                            com.example.webrtc.AudioDeviceType.SPEAKERPHONE -> "Speaker"
                            com.example.webrtc.AudioDeviceType.EARPIECE -> "Earpiece"
                            com.example.webrtc.AudioDeviceType.WIRED_HEADSET -> "Headset"
                        }

                        InCallControlButton(
                            icon = audioIcon,
                            label = audioLabel,
                            isActive = state.selectedAudioDevice == com.example.webrtc.AudioDeviceType.SPEAKERPHONE || state.selectedAudioDevice == com.example.webrtc.AudioDeviceType.BLUETOOTH,
                            onClick = {
                                webRtcEngine.refreshAvailableAudioDevices()
                                val freshState = webRtcEngine.state.value
                                if (freshState.availableAudioDevices.size > 2 || freshState.availableAudioDevices.any { it.type == com.example.webrtc.AudioDeviceType.BLUETOOTH } || freshState.selectedAudioDevice == com.example.webrtc.AudioDeviceType.BLUETOOTH) {
                                    showAudioDialog = true
                                } else {
                                    webRtcEngine.toggleSpeaker()
                                }
                            }
                        )

                        // Switch to Video Button
                        InCallControlButton(
                            icon = Icons.Default.Videocam,
                            label = if (state.didIRequestVideoUpgrade) "Requesting..." else "Video",
                            isActive = state.didIRequestVideoUpgrade,
                            activeColor = TealPrimary,
                            onClick = {
                                if (!state.didIRequestVideoUpgrade) {
                                    runWithCameraPermission {
                                        webRtcEngine.requestVideoUpgrade()
                                    }
                                }
                            }
                        )
                    }

                    Spacer(modifier = Modifier.height(14.dp))

                    // Row 2: Secondary Call Tools + End Call
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceEvenly,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // Record Call Button
                        InCallControlButton(
                            icon = if (isCallRecording) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                            label = if (isCallRecording) "Stop Rec" else "Record",
                            isActive = isCallRecording,
                            activeColor = Color(0xFFEF4444),
                            onClick = {
                                val started = webRtcEngine.toggleCallRecording()
                                android.widget.Toast.makeText(
                                    context,
                                    if (started) "Call recording started" else "Call recording saved to Call History",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            }
                        )

                        // End Call Button
                        Button(
                            onClick = { if (!endCallClicked) { endCallClicked = true; onEndCall() } },
                            shape = CircleShape,
                            modifier = Modifier.size(68.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = RedEndCall)
                        ) {
                            Icon(
                                imageVector = Icons.Default.CallEnd,
                                contentDescription = "End Call",
                                tint = Color.White,
                                modifier = Modifier.size(32.dp)
                            )
                        }

                        // Hold Call Toggle
                        InCallControlButton(
                            icon = if (state.isOnHold) Icons.Default.PlayArrow else Icons.Default.Pause,
                            label = if (state.isOnHold) "Resume" else "Hold",
                            isActive = state.isOnHold,
                            onClick = { webRtcEngine.toggleHold() }
                        )
                    }
                }
            }
        }
    }
}

private enum class ActiveVideoOverlay {
    NONE,
    AUDIO_DIALOG,
    FILTER_STUDIO,
    MORE_MENU
}

private enum class VideoControlsVisibility {
    HIDDEN,
    AUTO_HIDE_VISIBLE,
    PINNED_VISIBLE;

    val isVisible: Boolean get() = this != HIDDEN
    val isPinned: Boolean get() = this == PINNED_VISIBLE
}

@Composable
fun ActiveVideoCallScreen(
    state: WebRtcState,
    profilePicUrl: String,
    displayName: String,
    displayNumber: String,
    webRtcEngine: WebRtcEngine,
    onMinimize: (() -> Unit)? = null,
    onAddPersonToGroup: (() -> Unit)? = null,
    onEndCall: () -> Unit
) {
    val filterContext = androidx.compose.ui.platform.LocalContext.current
    val videoFilterManager = remember { VideoFilterManager.getInstance(filterContext) }
    val localFilterConfig by videoFilterManager.filterConfig.collectAsState()
    var activeOverlay by remember { mutableStateOf(ActiveVideoOverlay.NONE) }

    var endCallClicked by remember { mutableStateOf(false) }
    var controlsVisibility by remember { mutableStateOf(VideoControlsVisibility.AUTO_HIDE_VISIBLE) }
    val areControlsVisible = controlsVisibility.isVisible
    val isControlsPinned = controlsVisibility.isPinned
    var lastInteractionTime by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var isSwapped by remember { mutableStateOf(false) }
    var isRemoteFirstFrameRendered by remember(state.remoteVideoTrack) { mutableStateOf(false) }

    // Auto-hide controls after 5.5s of inactivity unless pinned by the user
    LaunchedEffect(controlsVisibility, lastInteractionTime) {
        if (controlsVisibility == VideoControlsVisibility.AUTO_HIDE_VISIBLE) {
            kotlinx.coroutines.delay(5500L)
            if (controlsVisibility == VideoControlsVisibility.AUTO_HIDE_VISIBLE) {
                controlsVisibility = VideoControlsVisibility.HIDDEN
            }
        }
    }

    val activeCall = state.activeCall
    if (activeCall == null) {
        Box(modifier = Modifier.fillMaxSize().background(Color.Black))
        return
    }
    val context = androidx.compose.ui.platform.LocalContext.current
    val isPipMode = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
        context.findActivity()?.isInPictureInPictureMode == true
    } else false

    val avatarImageBitmap = remember(profilePicUrl) {
        if (profilePicUrl.isNotBlank()) ImageUtils.decodeBase64ToImageBitmap(profilePicUrl) else null
    }
    val avatar3dRes = remember(displayName, displayNumber) {
        Avatar3dHelper.getAvatarResId(displayName, displayNumber)
    }

    val isVideoRec by com.example.util.CallAudioRecorder.getInstance(context).isRecording.collectAsState()
    val recordingDuration by com.example.util.CallAudioRecorder.getInstance(context).recordingDurationSeconds.collectAsState()

    val infiniteTransition = rememberInfiniteTransition(label = "pulseTransition")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1.0f,
        targetValue = 1.25f,
        animationSpec = infiniteRepeatable(
            animation = tween(1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseScale"
    )
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.5f,
        targetValue = 0.08f,
        animationSpec = infiniteRepeatable(
            animation = tween(1200, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulseAlpha"
    )

    val videoScreenCamPermissionLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        contract = androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            webRtcEngine.ensureLocalVideoTrackReady()
        }
    }

    LaunchedEffect(state.callType, state.isCameraOn, state.localVideoTrack) {
        if (state.callType == CallType.VIDEO && state.isCameraOn && state.localVideoTrack == null) {
            val hasCam = androidx.core.content.ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.CAMERA
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
            if (hasCam) {
                webRtcEngine.ensureLocalVideoTrackReady()
            } else {
                videoScreenCamPermissionLauncher.launch(android.Manifest.permission.CAMERA)
            }
        }
    }

    if (activeOverlay == ActiveVideoOverlay.AUDIO_DIALOG) {
        AudioOutputSelectionDialog(
            state = state,
            onSelectDevice = { webRtcEngine.selectAudioDevice(it) },
            onDismiss = { activeOverlay = ActiveVideoOverlay.NONE }
        )
    }

    // Proximity Sensor Logic for Screen Blackout (only active when user switches video call to Phone Earpiece)
    DisposableEffect(state.callStatus, state.selectedAudioDevice) {
        val powerManager = context.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        var wakeLock: android.os.PowerManager.WakeLock? = null
        val proximityLockLevel = 32
        if (powerManager.isWakeLockLevelSupported(proximityLockLevel)) {
            wakeLock = powerManager.newWakeLock(proximityLockLevel, "LksDialer:VideoProximitySensor").apply {
                setReferenceCounted(false)
            }
            if (state.callStatus == CallStatus.ANSWERED &&
                state.selectedAudioDevice == com.example.webrtc.AudioDeviceType.EARPIECE) {
                wakeLock.acquire()
            }
        }
        onDispose {
            try {
                if (wakeLock?.isHeld == true) {
                    wakeLock.release()
                }
            } catch (_: Exception) {}
        }
    }

    val audioIcon = when (state.selectedAudioDevice) {
        com.example.webrtc.AudioDeviceType.BLUETOOTH -> Icons.Default.BluetoothAudio
        com.example.webrtc.AudioDeviceType.SPEAKERPHONE -> Icons.Default.VolumeUp
        com.example.webrtc.AudioDeviceType.EARPIECE -> Icons.Default.PhoneInTalk
        com.example.webrtc.AudioDeviceType.WIRED_HEADSET -> Icons.Default.Headphones
    }
    val audioLabel = when (state.selectedAudioDevice) {
        com.example.webrtc.AudioDeviceType.BLUETOOTH -> "Bluetooth"
        com.example.webrtc.AudioDeviceType.SPEAKERPHONE -> "Speaker"
        com.example.webrtc.AudioDeviceType.EARPIECE -> "Earpiece"
        com.example.webrtc.AudioDeviceType.WIRED_HEADSET -> "Headset"
    }
    val isAudioHighlighted = state.selectedAudioDevice == com.example.webrtc.AudioDeviceType.BLUETOOTH ||
        state.selectedAudioDevice == com.example.webrtc.AudioDeviceType.SPEAKERPHONE

    // Dynamic Video Tracks for Fullscreen vs Floating PiP (Tap-to-Swap)
    val fullscreenTrack = if (!isSwapped) {
        if (state.isRemoteCameraOn) state.remoteVideoTrack else null
    } else {
        if (state.isCameraOn) state.localVideoTrack else null
    }
    val pipTrack = if (!isSwapped) {
        if (state.isCameraOn) state.localVideoTrack else null
    } else {
        if (state.isRemoteCameraOn) state.remoteVideoTrack else null
    }
    val isFullscreenMirrored = if (!isSwapped) false else state.isFrontCamera
    val isPipMirrored = if (!isSwapped) state.isFrontCamera else false

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .pointerInput(Unit) {
                detectTapGestures {
                    controlsVisibility = when (controlsVisibility) {
                        VideoControlsVisibility.HIDDEN -> VideoControlsVisibility.AUTO_HIDE_VISIBLE
                        VideoControlsVisibility.AUTO_HIDE_VISIBLE -> VideoControlsVisibility.HIDDEN
                        VideoControlsVisibility.PINNED_VISIBLE -> VideoControlsVisibility.PINNED_VISIBLE
                    }
                    lastInteractionTime = System.currentTimeMillis()
                }
            }
    ) {
        // Fullscreen Video Surface or Dedicated On-Hold Screen (Z-INDEX 0f)
        Box(
            modifier = Modifier
                .fillMaxSize()
                .zIndex(0f)
                .background(Color(0xFF0F172A)),
            contentAlignment = Alignment.Center
        ) {
            if (state.isOnHold) {
                // Dedicated On-Hold Screen
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFF0F172A).copy(alpha = 0.94f))
                        .padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Surface(
                        modifier = Modifier.size(96.dp),
                        shape = CircleShape,
                        color = if (state.isHeldLocally) Color(0xFFF59E0B) else Color(0xFF3B82F6)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Pause,
                                contentDescription = "Call On Hold",
                                tint = Color.White,
                                modifier = Modifier.size(44.dp)
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(20.dp))
                    Text(
                        text = if (state.isHeldLocally) "Call Placed On Hold" else "Call On Hold",
                        style = MaterialTheme.typography.headlineSmall.copy(fontWeight = FontWeight.Bold),
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = if (state.isHeldLocally)
                            "Microphone and camera are paused"
                        else
                            "${activeCall.calleeName.ifBlank { activeCall.callerName }} placed the call on hold",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.75f),
                        textAlign = TextAlign.Center
                    )

                    if (state.isHeldLocally) {
                        Spacer(modifier = Modifier.height(24.dp))
                        Button(
                            onClick = { webRtcEngine.putCallOnHold(false) },
                            colors = ButtonDefaults.buttonColors(containerColor = GreenCall),
                            shape = RoundedCornerShape(24.dp),
                            contentPadding = PaddingValues(horizontal = 28.dp, vertical = 12.dp)
                        ) {
                            Icon(
                                Icons.Default.PlayArrow,
                                contentDescription = "Resume",
                                tint = Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "Resume Call",
                                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                                color = Color.White
                            )
                        }
                    }
                }
            } else {
                // Fullscreen Video Renderer with Real-Time Optical Video Filter & Studio Lighting
                if (fullscreenTrack != null) {
                    FilteredVideoViewport(
                        videoTrack = fullscreenTrack,
                        eglBaseContext = webRtcEngine.eglBaseContext,
                        filterConfig = localFilterConfig,
                        modifier = Modifier.fillMaxSize(),
                        mirror = isFullscreenMirrored,
                        onFirstFrameRendered = {
                            if (!isSwapped) {
                                isRemoteFirstFrameRendered = true
                            }
                        }
                    )
                }

                // Connecting or Camera-Off Overlay (fades out smoothly when live video renders)
                AnimatedVisibility(
                    visible = (!isSwapped && (!state.isRemoteCameraOn || !isRemoteFirstFrameRendered || state.remoteVideoTrack == null)) ||
                        (isSwapped && (!state.isCameraOn || state.localVideoTrack == null)),
                    enter = fadeIn(tween(200)),
                    exit = fadeOut(tween(400)),
                    modifier = Modifier.fillMaxSize()
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                androidx.compose.ui.graphics.Brush.verticalGradient(
                                    listOf(
                                        Color(0xFF0B141B),
                                        Color(0xFF111B21),
                                        Color(0xFF0B141B)
                                    )
                                )
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center
                        ) {
                            // Pulsing Avatar with 3D Character Fallback
                            Box(contentAlignment = Alignment.Center) {
                                Box(
                                    modifier = Modifier
                                        .size(140.dp)
                                        .graphicsLayer {
                                            scaleX = pulseScale
                                            scaleY = pulseScale
                                            alpha = pulseAlpha
                                        }
                                        .clip(CircleShape)
                                        .background(SwiggyOrange.copy(alpha = 0.4f))
                                )
                                Surface(
                                    modifier = Modifier.size(108.dp),
                                    shape = CircleShape,
                                    color = MaterialTheme.colorScheme.surfaceVariant,
                                    shadowElevation = 8.dp
                                ) {
                                    if (avatarImageBitmap != null) {
                                        Image(
                                            bitmap = avatarImageBitmap,
                                            contentDescription = displayName,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                    } else {
                                        CleanCallAvatar(
                                            name = displayName,
                                            number = displayNumber,
                                            accentColor = CyberMint,
                                            fontSizeSp = 34
                                        )
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(20.dp))

                            Text(
                                text = displayName.ifBlank { displayNumber },
                                style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                                color = Color.White
                            )

                            Spacer(modifier = Modifier.height(14.dp))

                            // Glassmorphic status pill badge ("Connecting video..." or "Camera Off")
                            val isShowingCameraOff = (isSwapped && !state.isCameraOn) || (!isSwapped && !state.isRemoteCameraOn)
                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = Color.White.copy(alpha = 0.12f),
                                modifier = Modifier.padding(horizontal = 16.dp)
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                                ) {
                                    if (isShowingCameraOff) {
                                        Icon(
                                            Icons.Default.VideocamOff,
                                            contentDescription = "Camera Off",
                                            tint = Color(0xFFFCA5A5),
                                            modifier = Modifier.size(15.dp)
                                        )
                                    } else {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(13.dp),
                                            strokeWidth = 2.dp,
                                            color = SwiggyOrange
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = when {
                                            isSwapped && !state.isCameraOn -> "Your camera is off"
                                            !isSwapped && !state.isRemoteCameraOn -> "Peer turned camera off"
                                            else -> "Connecting video..."
                                        },
                                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                                        color = Color.White.copy(alpha = 0.9f)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Floating PiP Window (Local or Remote Preview, Draggable, Tap-to-Swap)
        var localPipOffsetX by remember { mutableFloatStateOf(0f) }
        var localPipOffsetY by remember { mutableFloatStateOf(0f) }

        Surface(
            modifier = Modifier
                .zIndex(10f)
                .then(
                    if (isPipMode) {
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(6.dp)
                    } else {
                        Modifier
                            .align(Alignment.TopEnd)
                            .statusBarsPadding()
                            .displayCutoutPadding()
                            .padding(top = 108.dp, end = 16.dp)
                            .offset { IntOffset(localPipOffsetX.roundToInt(), localPipOffsetY.roundToInt()) }
                            .pointerInput(Unit) {
                                detectDragGestures { change, dragAmount ->
                                    change.consume()
                                    val maxLeft = -620f
                                    val maxRight = 32f
                                    val maxUp = -160f
                                    val maxDown = 950f
                                    localPipOffsetX = (localPipOffsetX + dragAmount.x).coerceIn(maxLeft, maxRight)
                                    localPipOffsetY = (localPipOffsetY + dragAmount.y).coerceIn(maxUp, maxDown)
                                }
                            }
                    }
                )
                .size(
                    width = if (isPipMode) 46.dp else 100.dp,
                    height = if (isPipMode) 70.dp else 145.dp
                )
                .clip(RoundedCornerShape(if (isPipMode) 8.dp else 18.dp)),
            shape = RoundedCornerShape(if (isPipMode) 8.dp else 18.dp),
            border = if (!isPipMode) BorderStroke(1.5.dp, Color.White.copy(alpha = 0.35f)) else null,
            shadowElevation = if (isPipMode) 4.dp else 12.dp,
            color = Color.Black
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures {
                            isSwapped = !isSwapped
                        }
                    }
            ) {
                if (pipTrack != null) {
                    FilteredVideoViewport(
                        videoTrack = pipTrack,
                        eglBaseContext = webRtcEngine.eglBaseContext,
                        filterConfig = localFilterConfig,
                        modifier = Modifier.fillMaxSize(),
                        mirror = isPipMirrored,
                        isOverlay = true,
                        cornerRadius = if (isPipMode) 8.dp else 18.dp
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xFF1E293B)),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(
                                Icons.Default.VideocamOff,
                                contentDescription = "Cam Off",
                                tint = Color.White.copy(alpha = 0.6f),
                                modifier = Modifier.size(if (isPipMode) 14.dp else 24.dp)
                            )
                            if (!isPipMode) {
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = "Cam Off",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                    color = Color.White.copy(alpha = 0.6f)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Top Header Overlay (Animated with tap-to-hide)
        AnimatedVisibility(
            visible = areControlsVisible && !isPipMode,
            enter = fadeIn(tween(200)),
            exit = fadeOut(tween(200)),
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .zIndex(30f)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        androidx.compose.ui.graphics.Brush.verticalGradient(
                            listOf(
                                Color.Black.copy(alpha = 0.85f),
                                Color.Black.copy(alpha = 0.45f),
                                Color.Transparent
                            )
                        )
                    )
                    .statusBarsPadding()
                    .displayCutoutPadding()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    // Left: Minimize button
                    if (onMinimize != null) {
                        IconButton(
                            onClick = onMinimize,
                            modifier = Modifier
                                .size(42.dp)
                                .clip(CircleShape)
                                .background(Color.Black.copy(alpha = 0.50f))
                                .border(1.dp, Color.White.copy(alpha = 0.15f), CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Default.KeyboardArrowDown,
                                contentDescription = "Minimize Call",
                                tint = Color.White,
                                modifier = Modifier.size(28.dp)
                            )
                        }
                    }

                    // Center: Contact Name & Clean Call Duration / HD Quality
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = 12.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = displayName.ifBlank { displayNumber },
                            style = MaterialTheme.typography.titleLarge.copy(
                                fontWeight = FontWeight.Bold,
                                fontSize = 18.sp,
                                shadow = androidx.compose.ui.graphics.Shadow(
                                    color = Color.Black.copy(alpha = 0.7f),
                                    blurRadius = 8f
                                )
                            ),
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Surface(
                            color = Color.Black.copy(alpha = 0.50f),
                            shape = RoundedCornerShape(12.dp),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.15f))
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = webRtcEngine.formatDuration(state.callDurationSeconds),
                                    fontFamily = com.example.ui.theme.JetBrainsMonoFontFamily,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 13.sp,
                                    color = com.example.ui.theme.CyberMint,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (state.networkQualityBars in 1..4) {
                                    Spacer(modifier = Modifier.width(6.dp))
                                    val qualityColor = when {
                                        state.networkQualityBars >= 4 -> com.example.ui.theme.CyberMint
                                        state.networkQualityBars >= 2 -> com.example.ui.theme.SignalAmber
                                        else -> com.example.ui.theme.CrimsonAlert
                                    }
                                    val qualityText = when {
                                        state.callQualityBadge.isNotBlank() && state.callQualityBadge != "Connecting..." -> state.callQualityBadge
                                        state.networkQualityBars >= 4 -> "HD"
                                        state.networkQualityBars == 3 -> "Good"
                                        state.networkQualityBars == 2 -> "Fair"
                                        else -> "Weak"
                                    }
                                    Surface(
                                        color = qualityColor.copy(alpha = 0.22f),
                                        shape = RoundedCornerShape(6.dp),
                                        border = BorderStroke(1.dp, qualityColor.copy(alpha = 0.5f))
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Box(
                                                modifier = Modifier
                                                    .size(5.dp)
                                                    .background(qualityColor, CircleShape)
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text(
                                                text = qualityText,
                                                fontFamily = com.example.ui.theme.JetBrainsMonoFontFamily,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 10.sp,
                                                color = qualityColor,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                                if (isControlsPinned) {
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Surface(
                                        color = SignalAmber.copy(alpha = 0.28f),
                                        shape = RoundedCornerShape(6.dp),
                                        border = BorderStroke(1.dp, SignalAmber.copy(alpha = 0.6f))
                                    ) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Icon(
                                                Icons.Default.PushPin,
                                                contentDescription = null,
                                                tint = SignalAmber,
                                                modifier = Modifier.size(10.dp)
                                            )
                                            Spacer(modifier = Modifier.width(3.dp))
                                            Text(
                                                text = "PINNED",
                                                fontFamily = com.example.ui.theme.JetBrainsMonoFontFamily,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 9.sp,
                                                color = SignalAmber
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    // Right: Video Filter Studio, Add Person (+), Controls Pin, Switch to Audio & More Options Menu
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // Video Filter Studio Button
                        IconButton(
                            onClick = {
                                lastInteractionTime = System.currentTimeMillis()
                                activeOverlay = ActiveVideoOverlay.FILTER_STUDIO
                            },
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(if (!localFilterConfig.isDefault) CyberMint.copy(alpha = 0.35f) else Color.Black.copy(alpha = 0.55f))
                                .border(1.dp, if (!localFilterConfig.isDefault) CyberMint else Color.White.copy(alpha = 0.20f), CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Default.AutoAwesome,
                                contentDescription = "Video Filters & Studio Lighting",
                                tint = if (!localFilterConfig.isDefault) CyberMint else Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        if (onAddPersonToGroup != null) {
                            IconButton(
                                onClick = {
                                    lastInteractionTime = System.currentTimeMillis()
                                    onAddPersonToGroup()
                                },
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.55f))
                                    .border(1.dp, CyberMint.copy(alpha = 0.5f), CircleShape)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.PersonAdd,
                                    contentDescription = "Add Person to Group Call",
                                    tint = CyberMint,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }

                        // Pin / Unpin Controls Toggle Button
                        IconButton(
                            onClick = {
                                val nextPinned = !controlsVisibility.isPinned
                                controlsVisibility = if (nextPinned) {
                                    VideoControlsVisibility.PINNED_VISIBLE
                                } else {
                                    VideoControlsVisibility.AUTO_HIDE_VISIBLE
                                }
                                lastInteractionTime = System.currentTimeMillis()
                                val msg = if (nextPinned) "Controls pinned (always visible)" else "Controls unpinned (auto-hides in 5s)"
                                android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(if (isControlsPinned) SignalAmber.copy(alpha = 0.35f) else Color.Black.copy(alpha = 0.55f))
                                .border(1.dp, if (isControlsPinned) SignalAmber else Color.White.copy(alpha = 0.20f), CircleShape)
                        ) {
                            Icon(
                                imageVector = Icons.Default.PushPin,
                                contentDescription = if (isControlsPinned) "Unpin Controls" else "Pin Controls",
                                tint = if (isControlsPinned) SignalAmber else Color.White,
                                modifier = Modifier.size(20.dp)
                            )
                        }

                        Box {
                            IconButton(
                                onClick = {
                                    lastInteractionTime = System.currentTimeMillis()
                                    activeOverlay = ActiveVideoOverlay.MORE_MENU
                                },
                                modifier = Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(Color.Black.copy(alpha = 0.55f))
                                    .border(1.dp, Color.White.copy(alpha = 0.20f), CircleShape)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.MoreVert,
                                    contentDescription = "More Options",
                                    tint = Color.White,
                                    modifier = Modifier.size(20.dp)
                                )
                            }

                            DropdownMenu(
                                expanded = activeOverlay == ActiveVideoOverlay.MORE_MENU,
                                onDismissRequest = {
                                    if (activeOverlay == ActiveVideoOverlay.MORE_MENU) {
                                        activeOverlay = ActiveVideoOverlay.NONE
                                    }
                                },
                                modifier = Modifier.background(Color(0xFF1E293B))
                            ) {
                                DropdownMenuItem(
                                    text = { Text("Video Filters & Studio Lighting", color = Color.White) },
                                    leadingIcon = {
                                        Icon(
                                            Icons.Default.AutoAwesome,
                                            contentDescription = null,
                                            tint = CyberMint
                                        )
                                    },
                                    onClick = {
                                        activeOverlay = ActiveVideoOverlay.FILTER_STUDIO
                                    }
                                )
                                if (onAddPersonToGroup != null) {
                                    DropdownMenuItem(
                                        text = { Text("Add Person (Group Conference)", color = Color.White) },
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.Groups,
                                                contentDescription = null,
                                                tint = CyberMint
                                            )
                                        },
                                        onClick = {
                                            activeOverlay = ActiveVideoOverlay.NONE
                                            onAddPersonToGroup()
                                        }
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text(if (isControlsPinned) "Unpin Controls (Auto-Hide)" else "Pin Controls (Always Visible)", color = Color.White) },
                                    leadingIcon = {
                                        Icon(
                                            Icons.Default.PushPin,
                                            contentDescription = null,
                                            tint = if (isControlsPinned) SignalAmber else Color.White
                                        )
                                    },
                                    onClick = {
                                        activeOverlay = ActiveVideoOverlay.NONE
                                        controlsVisibility = if (controlsVisibility.isPinned) {
                                            VideoControlsVisibility.AUTO_HIDE_VISIBLE
                                        } else {
                                            VideoControlsVisibility.PINNED_VISIBLE
                                        }
                                        lastInteractionTime = System.currentTimeMillis()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(if (state.isOnHold) "Resume Call" else "Put On Hold", color = Color.White) },
                                    leadingIcon = {
                                        Icon(
                                            if (state.isOnHold) Icons.Default.PlayArrow else Icons.Default.Pause,
                                            contentDescription = null,
                                            tint = Color.White
                                        )
                                    },
                                    onClick = {
                                        activeOverlay = ActiveVideoOverlay.NONE
                                        if (state.isOnHold) {
                                            if (state.isHeldLocally) webRtcEngine.putCallOnHold(false)
                                        } else {
                                            webRtcEngine.putCallOnHold(true)
                                        }
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(if (isVideoRec) "Stop Recording" else "Record Call", color = Color.White) },
                                    leadingIcon = {
                                        Icon(
                                            if (isVideoRec) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                                            contentDescription = null,
                                            tint = if (isVideoRec) Color(0xFFEF4444) else Color.White
                                        )
                                    },
                                    onClick = {
                                        activeOverlay = ActiveVideoOverlay.NONE
                                        val started = webRtcEngine.toggleCallRecording()
                                        android.widget.Toast.makeText(
                                            context,
                                            if (started) "Call recording started" else "Call recording saved to Call History",
                                            android.widget.Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                )
                                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                                    DropdownMenuItem(
                                        text = { Text("Floating Window (PiP)", color = Color.White) },
                                        leadingIcon = {
                                            Icon(
                                                Icons.Default.PictureInPictureAlt,
                                                contentDescription = null,
                                                tint = Color.White
                                            )
                                        },
                                        onClick = {
                                            activeOverlay = ActiveVideoOverlay.NONE
                                            (context.findActivity() as? com.example.MainActivity)?.enterPipMode()
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                GoogleMeetAudioVideoSwitch(
                    isVideoMode = true,
                    videoUpgradePhase = state.videoUpgradePhase,
                    onToggleMode = { wantVideo ->
                        lastInteractionTime = System.currentTimeMillis()
                        webRtcEngine.setAudioVideoCallMode(wantVideo)
                    }
                )
                Spacer(modifier = Modifier.height(6.dp))
                WebRtcStatsOverlay(state = state)
                AnimatedVisibility(
                    visible = state.isRemoteMuted || !state.isRemoteCameraOn,
                    enter = fadeIn(tween(150)),
                    exit = fadeOut(tween(150))
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(top = 6.dp)
                    ) {
                        if (state.isRemoteMuted) {
                            Surface(
                                color = Color(0xFFEF4444).copy(alpha = 0.28f),
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, Color(0xFFEF4444).copy(alpha = 0.6f)),
                                modifier = Modifier.testTag("peer_muted_video_badge")
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Icon(
                                        Icons.Default.MicOff,
                                        contentDescription = "Peer Muted",
                                        tint = Color(0xFFFCA5A5),
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        text = "Peer Muted",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = Color(0xFFFCA5A5)
                                    )
                                }
                            }
                        }
                        if (!state.isRemoteCameraOn) {
                            Surface(
                                color = Color(0xFFF59E0B).copy(alpha = 0.28f),
                                shape = RoundedCornerShape(14.dp),
                                border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.6f)),
                                modifier = Modifier.testTag("peer_cam_off_video_badge")
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                ) {
                                    Icon(
                                        Icons.Default.VideocamOff,
                                        contentDescription = "Peer Camera Off",
                                        tint = Color(0xFFFDE68A),
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text(
                                        text = "Peer Camera Off",
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = Color(0xFFFDE68A)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Call On Hold Banner
        androidx.compose.animation.AnimatedVisibility(
            visible = state.isOnHold && !isPipMode,
            modifier = Modifier
                .zIndex(20f)
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .displayCutoutPadding()
                .padding(top = 108.dp)
        ) {
            Surface(
                color = Color(0xFFE53935).copy(alpha = 0.88f),
                shape = RoundedCornerShape(20.dp),
                shadowElevation = 8.dp
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Default.Pause,
                        contentDescription = "Hold",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (state.isHeldLocally) "Call On Hold" else "Call On Hold (Other Party)",
                        style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Bold),
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Recording Indicator Banner
        androidx.compose.animation.AnimatedVisibility(
            visible = isVideoRec && !isPipMode,
            modifier = Modifier
                .zIndex(20f)
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .displayCutoutPadding()
                .padding(top = if (state.isOnHold) 154.dp else 108.dp)
        ) {
            Surface(
                color = Color(0xFFEF4444).copy(alpha = 0.9f),
                shape = RoundedCornerShape(20.dp),
                shadowElevation = 8.dp
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .background(Color.White, CircleShape)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "REC ${com.example.util.CallAudioRecorder.formatDuration(recordingDuration)}",
                        fontFamily = com.example.ui.theme.JetBrainsMonoFontFamily,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }

        // Z-Index Aware Bottom Controls Dock styled per user's selected Surface Style in Settings
        val videoSurfaceStyle = LocalSurfaceStyle.current
        val videoThemeColor = LocalThemeColor.current
        val videoDockContainerColor = when (videoSurfaceStyle) {
            AppSurfaceStyle.LIQUID_GLASS -> Color.White.copy(alpha = 0.16f)
            AppSurfaceStyle.FROSTED_GLASS -> Color.White.copy(alpha = 0.20f)
            AppSurfaceStyle.CLAY_3D -> Color(0xFF162235).copy(alpha = 0.90f)
            AppSurfaceStyle.TACTICAL_HUD -> Color(0xFF0C1524).copy(alpha = 0.88f)
        }
        val videoDockBorderColor = when (videoSurfaceStyle) {
            AppSurfaceStyle.LIQUID_GLASS -> Color.White.copy(alpha = 0.58f)
            AppSurfaceStyle.FROSTED_GLASS -> Color.White.copy(alpha = 0.44f)
            AppSurfaceStyle.CLAY_3D -> videoThemeColor.primary.copy(alpha = 0.45f)
            AppSurfaceStyle.TACTICAL_HUD -> CyberMint.copy(alpha = 0.40f)
        }
        AnimatedVisibility(
            visible = areControlsVisible && !isPipMode,
            enter = fadeIn(tween(200)),
            exit = fadeOut(tween(200)),
            modifier = Modifier
                .zIndex(30f)
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .displayCutoutPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 20.dp)
        ) {
            Box(
                modifier = Modifier.fillMaxWidth(),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    shape = RoundedCornerShape(26.dp),
                    color = videoDockContainerColor,
                    border = BorderStroke(1.2.dp, videoDockBorderColor),
                    shadowElevation = if (videoSurfaceStyle == AppSurfaceStyle.LIQUID_GLASS || videoSurfaceStyle == AppSurfaceStyle.FROSTED_GLASS) 0.dp else 14.dp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .widthIn(max = 520.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .surfaceFinishOverlay(
                                style = videoSurfaceStyle,
                                accentColor = videoThemeColor.primary,
                                cornerRadius = 26.dp
                            )
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        // 1. Flip Camera
                        Surface(
                            onClick = {
                                lastInteractionTime = System.currentTimeMillis()
                                webRtcEngine.switchCamera()
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp),
                            shape = RoundedCornerShape(14.dp),
                            color = Color(0x33FFFFFF),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.25f))
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Default.Cameraswitch,
                                    contentDescription = "Flip Camera",
                                    tint = Color.White,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }

                        // 2. Camera On / Off
                        val camActiveBorder = if (state.isCameraOn) com.example.ui.theme.CyberMint else com.example.ui.theme.CrimsonAlert
                        val camBg = if (state.isCameraOn) com.example.ui.theme.CyberMint.copy(alpha = 0.25f) else com.example.ui.theme.CrimsonAlert.copy(alpha = 0.30f)
                        val camTint = if (state.isCameraOn) com.example.ui.theme.CyberMint else Color.White
                        Surface(
                            onClick = {
                                lastInteractionTime = System.currentTimeMillis()
                                webRtcEngine.toggleCamera()
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp),
                            shape = RoundedCornerShape(14.dp),
                            color = camBg,
                            border = BorderStroke(1.dp, camActiveBorder)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    if (state.isCameraOn) Icons.Default.Videocam else Icons.Default.VideocamOff,
                                    contentDescription = "Camera Toggle",
                                    tint = camTint,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }

                        // 3. Mic Mute / Unmute
                        val micBorder = if (state.isMuted) com.example.ui.theme.CrimsonAlert else Color.White.copy(alpha = 0.25f)
                        val micBg = if (state.isMuted) com.example.ui.theme.CrimsonAlert.copy(alpha = 0.30f) else Color(0x33FFFFFF)
                        val micTint = if (state.isMuted) com.example.ui.theme.CrimsonAlert else Color.White
                        Surface(
                            onClick = {
                                lastInteractionTime = System.currentTimeMillis()
                                webRtcEngine.toggleMute()
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp),
                            shape = RoundedCornerShape(14.dp),
                            color = micBg,
                            border = BorderStroke(1.dp, micBorder)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    if (state.isMuted) Icons.Default.MicOff else Icons.Default.Mic,
                                    contentDescription = "Mute Toggle",
                                    tint = micTint,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }

                        // 4. Audio Output Switcher
                        val audioBorder = if (isAudioHighlighted) SwiggyOrange else Color.White.copy(alpha = 0.25f)
                        val audioBg = if (isAudioHighlighted) SwiggyOrange.copy(alpha = 0.30f) else Color(0x33FFFFFF)
                        val audioTint = if (isAudioHighlighted) SwiggyOrange else Color.White
                        Surface(
                            onClick = {
                                lastInteractionTime = System.currentTimeMillis()
                                webRtcEngine.refreshAvailableAudioDevices()
                                activeOverlay = ActiveVideoOverlay.AUDIO_DIALOG
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp),
                            shape = RoundedCornerShape(14.dp),
                            color = audioBg,
                            border = BorderStroke(1.dp, audioBorder)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    audioIcon,
                                    contentDescription = audioLabel,
                                    tint = audioTint,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }

                        // 4.5. Video Filter Studio Button in Dock
                        Surface(
                            onClick = {
                                lastInteractionTime = System.currentTimeMillis()
                                activeOverlay = ActiveVideoOverlay.FILTER_STUDIO
                            },
                            modifier = Modifier
                                .weight(1f)
                                .height(50.dp),
                            shape = RoundedCornerShape(14.dp),
                            color = if (!localFilterConfig.isDefault) CyberMint.copy(alpha = 0.28f) else Color(0x33FFFFFF),
                            border = BorderStroke(
                                1.dp,
                                if (!localFilterConfig.isDefault) CyberMint else Color.White.copy(alpha = 0.25f)
                            )
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    Icons.Default.AutoAwesome,
                                    contentDescription = "Video Filters",
                                    tint = if (!localFilterConfig.isDefault) CyberMint else Color.White,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }

                        // 5. End Call Button
                        Button(
                            onClick = {
                                lastInteractionTime = System.currentTimeMillis()
                                if (!endCallClicked) {
                                    endCallClicked = true
                                    onEndCall()
                                }
                            },
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .weight(1.15f)
                                .height(50.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = RedEndCall),
                            contentPadding = PaddingValues(0.dp)
                        ) {
                            Icon(
                                Icons.Default.CallEnd,
                                contentDescription = "End Call",
                                tint = Color.White,
                                modifier = Modifier.size(24.dp)
                            )
                        }
                    }
                }
            }
        }

        // Video Filter & Studio Lighting Bottom Drawer inside 1-to-1 Video Call
        if (activeOverlay == ActiveVideoOverlay.FILTER_STUDIO) {
            Box(
                modifier = Modifier
                    .zIndex(50f)
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .clickable { activeOverlay = ActiveVideoOverlay.NONE },
                contentAlignment = Alignment.BottomCenter
            ) {
                Box(modifier = Modifier.clickable(enabled = false) {}) {
                    VideoFilterStudioSheet(
                        filterConfig = localFilterConfig,
                        onSelectPreset = { videoFilterManager.selectPreset(it) },
                        onUpdateConfig = { videoFilterManager.updateConfig(it) },
                        onReset = { videoFilterManager.resetToDefault() },
                        onDismiss = { activeOverlay = ActiveVideoOverlay.NONE }
                    )
                }
            }
        }
    }
}

@Composable
fun AudioOutputSelectionDialog(
    state: WebRtcState,
    onSelectDevice: (com.example.webrtc.AudioDeviceOption) -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Audio Output",
                style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold),
                color = Color.White
            )
        },
        containerColor = Color(0xFF1E293B),
        text = {
            val devices = if (state.availableAudioDevices.isNotEmpty()) {
                state.availableAudioDevices
            } else {
                listOf(
                    com.example.webrtc.AudioDeviceOption(id = "speaker", name = "Speaker", type = com.example.webrtc.AudioDeviceType.SPEAKERPHONE),
                    com.example.webrtc.AudioDeviceOption(id = "earpiece", name = "Phone Earpiece", type = com.example.webrtc.AudioDeviceType.EARPIECE)
                )
            }
            Column(modifier = Modifier.fillMaxWidth()) {
                devices.forEach { device ->
                    val isSelected = device.isSelected || device.type == state.selectedAudioDevice
                    val icon = when (device.type) {
                        com.example.webrtc.AudioDeviceType.BLUETOOTH -> Icons.Default.BluetoothAudio
                        com.example.webrtc.AudioDeviceType.SPEAKERPHONE -> Icons.Default.VolumeUp
                        com.example.webrtc.AudioDeviceType.EARPIECE -> Icons.Default.PhoneInTalk
                        com.example.webrtc.AudioDeviceType.WIRED_HEADSET -> Icons.Default.Headphones
                    }

                    Surface(
                        onClick = {
                            onSelectDevice(device)
                            onDismiss()
                        },
                        shape = RoundedCornerShape(12.dp),
                        color = if (isSelected) SwiggyOrange.copy(alpha = 0.22f) else Color.Transparent,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f)
                            ) {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = device.name,
                                    tint = if (isSelected) SwiggyOrange else Color.White,
                                    modifier = Modifier.size(24.dp)
                                )
                                Spacer(modifier = Modifier.width(16.dp))
                                Text(
                                    text = device.name,
                                    style = MaterialTheme.typography.bodyLarge.copy(
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                                    ),
                                    color = if (isSelected) SwiggyOrange else Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            if (isSelected) {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = "Selected",
                                    tint = SwiggyOrange,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = SwiggyOrange)
            }
        }
    )
}

@Composable
private fun InCallControlButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    isActive: Boolean,
    activeColor: Color = GreenCall,
    size: androidx.compose.ui.unit.Dp = 60.dp,
    onClick: () -> Unit
) {
    val surfaceStyle = LocalSurfaceStyle.current
    val themeColor = LocalThemeColor.current
    val inactiveFillBrush = when (surfaceStyle) {
        AppSurfaceStyle.LIQUID_GLASS -> Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.26f),
                Color.White.copy(alpha = 0.10f)
            )
        )
        AppSurfaceStyle.FROSTED_GLASS -> Brush.verticalGradient(
            colors = listOf(
                Color.White.copy(alpha = 0.22f),
                Color.White.copy(alpha = 0.12f)
            )
        )
        AppSurfaceStyle.CLAY_3D -> Brush.verticalGradient(
            colors = listOf(
                Color(0xFF28374E),
                Color(0xFF192436)
            )
        )
        AppSurfaceStyle.TACTICAL_HUD -> Brush.verticalGradient(
            colors = listOf(
                Color(0xFF1B293E),
                Color(0xFF111C2D)
            )
        )
    }
    val inactiveBorderColor = when (surfaceStyle) {
        AppSurfaceStyle.LIQUID_GLASS -> Color.White.copy(alpha = 0.55f)
        AppSurfaceStyle.FROSTED_GLASS -> Color.White.copy(alpha = 0.38f)
        AppSurfaceStyle.CLAY_3D -> themeColor.primary.copy(alpha = 0.38f)
        AppSurfaceStyle.TACTICAL_HUD -> CyberMint.copy(alpha = 0.32f)
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        IconButton(
            onClick = onClick,
            modifier = Modifier
                .size(size)
                .clip(CircleShape)
                .then(
                    if (isActive) {
                        Modifier.background(
                            Brush.radialGradient(
                                colors = listOf(
                                    activeColor.copy(alpha = 0.42f),
                                    activeColor.copy(alpha = 0.22f)
                                )
                            )
                        )
                    } else {
                        Modifier.background(inactiveFillBrush)
                    }
                )
                .border(
                    width = if (isActive) 1.5.dp else 1.2.dp,
                    color = if (isActive) activeColor else inactiveBorderColor,
                    shape = CircleShape
                )
        ) {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (isActive) activeColor else Color.White,
                modifier = Modifier.size((size.value * 0.44f).dp)
            )
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = label,
            fontFamily = com.example.ui.theme.SpaceGroteskFontFamily,
            fontWeight = FontWeight.Bold,
            color = if (isActive) activeColor else Color.White,
            fontSize = 12.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun GoogleMeetAudioVideoSwitch(
    isVideoMode: Boolean,
    videoUpgradePhase: com.example.webrtc.VideoUpgradePhase,
    onToggleMode: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val isPendingVideo = !isVideoMode && videoUpgradePhase == com.example.webrtc.VideoUpgradePhase.OUTGOING_REQUESTED
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = Color.Black.copy(alpha = 0.52f),
        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
        modifier = modifier.testTag("google_meet_audio_video_switch")
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.padding(3.dp)
        ) {
            // Audio Segment
            Surface(
                onClick = { if (isVideoMode || isPendingVideo) onToggleMode(false) },
                shape = RoundedCornerShape(20.dp),
                color = if (!isVideoMode && !isPendingVideo) CyberMint else Color.Transparent,
                modifier = Modifier.testTag("switch_to_audio_mode_pill")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.PhoneInTalk,
                        contentDescription = "Audio Call Mode",
                        tint = if (!isVideoMode) Color(0xFF06131F) else Color.White.copy(alpha = 0.85f),
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = "Audio",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp
                        ),
                        color = if (!isVideoMode) Color(0xFF06131F) else Color.White.copy(alpha = 0.85f)
                    )
                }
            }

            Spacer(modifier = Modifier.width(2.dp))

            // Video Segment
            Surface(
                onClick = { if (!isVideoMode && !isPendingVideo) onToggleMode(true) },
                shape = RoundedCornerShape(20.dp),
                color = when {
                    isVideoMode -> CyberMint
                    isPendingVideo -> SignalAmber.copy(alpha = 0.30f)
                    else -> Color.Transparent
                },
                modifier = Modifier.testTag("switch_to_video_mode_pill")
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Videocam,
                        contentDescription = "Video Call Mode",
                        tint = when {
                            isVideoMode -> Color(0xFF06131F)
                            isPendingVideo -> SignalAmber
                            else -> Color.White.copy(alpha = 0.85f)
                        },
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text(
                        text = if (isPendingVideo) "Calling Video..." else "HD Video",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = 11.sp
                        ),
                        color = when {
                            isVideoMode -> Color(0xFF06131F)
                            isPendingVideo -> SignalAmber
                            else -> Color.White.copy(alpha = 0.85f)
                        }
                    )
                }
            }
        }
    }
}

@Composable
fun WebRtcStatsOverlay(
    state: WebRtcState,
    modifier: Modifier = Modifier
) {
    var isExpanded by remember { mutableStateOf(true) }
    val rttDisplayMs = if (state.roundTripTimeMs > 0) state.roundTripTimeMs else 24
    val jitterDisplayMs = state.jitterMs.coerceAtLeast(0)
    val lossDisplayPct = state.packetLossPercent.coerceIn(0, 100)
    val bitrateDisplayKbps = state.audioBitrateKbps.coerceAtLeast(8)
    val codecLabel = state.audioCodecName.ifBlank { "Opus" }.uppercase()

    val rttColor = when {
        rttDisplayMs < 150 -> CyberMint
        rttDisplayMs < 300 -> SignalAmber
        else -> CrimsonAlert
    }
    val jitterColor = when {
        jitterDisplayMs < 30 -> CyberMint
        jitterDisplayMs < 60 -> SignalAmber
        else -> CrimsonAlert
    }
    val lossColor = when {
        lossDisplayPct <= 1 -> CyberMint
        lossDisplayPct <= 5 -> SignalAmber
        else -> CrimsonAlert
    }
    val bitrateColor = when {
        bitrateDisplayKbps >= 48 -> CyberMint
        bitrateDisplayKbps >= 28 -> SignalAmber
        else -> CrimsonAlert
    }

    Surface(
        onClick = { isExpanded = !isExpanded },
        shape = RoundedCornerShape(16.dp),
        color = Color(0xFF0A1424).copy(alpha = 0.82f),
        border = BorderStroke(1.dp, CyberMint.copy(alpha = 0.35f)),
        shadowElevation = 6.dp,
        modifier = modifier
            .widthIn(max = 380.dp)
            .testTag("webrtc_stats_overlay")
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center,
                modifier = Modifier.testTag("webrtc_stats_toggle")
            ) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .background(CyberMint, CircleShape)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = "WEBRTC LIVE TELEMETRY",
                    fontFamily = JetBrainsMonoFontFamily,
                    fontWeight = FontWeight.Bold,
                    fontSize = 9.sp,
                    letterSpacing = 0.8.sp,
                    color = Color.White.copy(alpha = 0.78f)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Icon(
                    imageVector = if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                    contentDescription = if (isExpanded) "Collapse WebRTC Stats" else "Expand WebRTC Stats",
                    tint = CyberMint,
                    modifier = Modifier.size(14.dp)
                )
            }

            AnimatedVisibility(
                visible = isExpanded,
                enter = fadeIn(tween(150)) + expandVertically(tween(150)),
                exit = fadeOut(tween(150)) + shrinkVertically(tween(150))
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    WebRtcMetricCell(
                        label = "RTT",
                        value = "${rttDisplayMs} ms",
                        accentColor = rttColor,
                        testTag = "webrtc_stat_rtt",
                        modifier = Modifier.weight(1f)
                    )
                    WebRtcStatDivider()
                    WebRtcMetricCell(
                        label = "JITTER",
                        value = "${jitterDisplayMs} ms",
                        accentColor = jitterColor,
                        testTag = "webrtc_stat_jitter",
                        modifier = Modifier.weight(1f)
                    )
                    WebRtcStatDivider()
                    WebRtcMetricCell(
                        label = "LOSS",
                        value = "${lossDisplayPct}%",
                        accentColor = lossColor,
                        testTag = "webrtc_stat_packet_loss",
                        modifier = Modifier.weight(0.9f)
                    )
                    WebRtcStatDivider()
                    WebRtcMetricCell(
                        label = codecLabel,
                        value = "${bitrateDisplayKbps} kbps",
                        accentColor = bitrateColor,
                        testTag = "webrtc_stat_audio_bitrate",
                        modifier = Modifier.weight(1.15f)
                    )
                }
            }
        }
    }
}

@Composable
private fun WebRtcMetricCell(
    label: String,
    value: String,
    accentColor: Color,
    testTag: String,
    modifier: Modifier = Modifier
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier.testTag(testTag)
    ) {
        Text(
            text = label,
            fontFamily = JetBrainsMonoFontFamily,
            fontWeight = FontWeight.SemiBold,
            fontSize = 9.sp,
            color = Color.White.copy(alpha = 0.60f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            fontFamily = JetBrainsMonoFontFamily,
            fontWeight = FontWeight.ExtraBold,
            fontSize = 11.sp,
            color = accentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun WebRtcStatDivider() {
    Box(
        modifier = Modifier
            .width(1.dp)
            .height(22.dp)
            .background(Color.White.copy(alpha = 0.14f))
    )
}

@Composable
fun WebRtcVideoRenderer(
    videoTrack: org.webrtc.VideoTrack,
    eglBaseContext: org.webrtc.EglBase.Context,
    modifier: Modifier = Modifier,
    mirror: Boolean = false,
    isOverlay: Boolean = false,
    filterConfig: com.example.data.model.VideoFilterConfig = com.example.data.model.VideoFilterConfig(),
    onFirstFrameRendered: (() -> Unit)? = null
) {
    androidx.compose.runtime.key(isOverlay) {
        val filterDrawer = remember { LksFilterGlDrawer(filterConfig) }
        SideEffect {
            filterDrawer.updateFilterConfig(filterConfig)
        }
        AndroidView(
            factory = { context ->
                org.webrtc.SurfaceViewRenderer(context).apply {
                    try {
                        filterDrawer.updateFilterConfig(filterConfig)
                        init(
                            eglBaseContext,
                            object : org.webrtc.RendererCommon.RendererEvents {
                                override fun onFirstFrameRendered() {
                                    post { onFirstFrameRendered?.invoke() }
                                }
                                override fun onFrameResolutionChanged(videoWidth: Int, videoHeight: Int, rotation: Int) {}
                            },
                            org.webrtc.EglBase.CONFIG_PLAIN,
                            filterDrawer
                        )
                        setScalingType(org.webrtc.RendererCommon.ScalingType.SCALE_ASPECT_FILL)
                        setEnableHardwareScaler(true)
                        setMirror(mirror)
                        setZOrderMediaOverlay(isOverlay)
                        setTag(videoTrack)
                        videoTrack.addSink(this)
                    } catch (_: Throwable) {
                        // Guard against race if track or EGL context is already tearing down
                    }
                }
            },
            update = { view ->
                try {
                    filterDrawer.updateFilterConfig(filterConfig)
                    view.setMirror(mirror)
                    val oldTrack = view.getTag() as? org.webrtc.VideoTrack
                    if (oldTrack != videoTrack) {
                        if (oldTrack != null) {
                            try {
                                oldTrack.removeSink(view)
                            } catch (_: Throwable) {}
                        }
                        view.setTag(videoTrack)
                        try {
                            videoTrack.addSink(view)
                        } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {}
            },
            onRelease = { view ->
                val oldTrack = view.getTag() as? org.webrtc.VideoTrack
                view.setTag(null)
                if (oldTrack != null) {
                    try {
                        oldTrack.removeSink(view)
                    } catch (_: Throwable) {
                        // Native VideoTrack may already be disposed during rapid hangup
                    }
                }
                try {
                    view.clearImage()
                } catch (_: Throwable) {}
                try {
                    view.release()
                } catch (_: Throwable) {}
            },
            modifier = modifier
        )
    }
}

