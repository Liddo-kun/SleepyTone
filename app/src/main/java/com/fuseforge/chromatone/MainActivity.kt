package com.fuseforge.chromatone

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Timer
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.livedata.observeAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.fuseforge.chromatone.ui.theme.*
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    private val mainViewModel: MainViewModel by viewModels()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Playback is on the alarm stream, so that is what the volume keys should adjust here.
        volumeControlStream = AudioManager.STREAM_ALARM
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        setContent {
            SleepyToneTheme {
                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    containerColor = Surface
                ) { innerPadding ->
                    MainScreen(mainViewModel, Modifier.padding(innerPadding))
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        mainViewModel.refreshAlarmVolume()
    }
}

private const val TIMER_STEP_MINUTES = 15

private fun formatTime(totalSeconds: Int): String {
    val hrs = totalSeconds / 3600
    val mins = (totalSeconds % 3600) / 60
    val secs = totalSeconds % 60
    return String.format(Locale.US, "%02d:%02d:%02d", hrs, mins, secs)
}

@Composable
fun MainScreen(viewModel: MainViewModel, modifier: Modifier = Modifier) {
    val volumes by viewModel.soundVolumes.observeAsState(emptyMap())
    val sources by viewModel.sourceOrder.observeAsState(ALL_SOUND_SOURCES)
    val saved by viewModel.savedVolumes.observeAsState(emptyMap())
    val isPlaying by viewModel.isPlaying.observeAsState(false)
    val timerMinutes by viewModel.timerMinutes.observeAsState(0)
    val remainingSeconds by viewModel.remainingSeconds.observeAsState(null)
    val alarmVolume by viewModel.alarmVolume.observeAsState(viewModel.alarmVolumeRange.first)
    val alarmVolumeRange = viewModel.alarmVolumeRange
    var showInfoDialog by remember { mutableStateOf(false) }

    Box(
        modifier = modifier
            .background(Surface)
            .fillMaxSize()
    ) {
        Column(
            modifier = Modifier.fillMaxSize(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Top
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 16.dp, start = 20.dp, end = 12.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "SLEEPYTONE",
                    style = MaterialTheme.typography.titleMedium,
                    color = TextPrimary,
                    modifier = Modifier.weight(1f)
                )
                if (isPlaying && remainingSeconds != null) {
                    Text(
                        text = formatTime(remainingSeconds ?: 0),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                        modifier = Modifier.padding(end = 8.dp)
                    )
                }
                IconButton(
                    onClick = { showInfoDialog = true },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Default.Info,
                        contentDescription = "Info",
                        tint = TextMuted
                    )
                }
            }

            // Sound grid
            SoundGrid(
                sources = sources,
                volumes = volumes,
                savedVolumes = saved,
                onToggle = { viewModel.toggleSound(it) },
                onVolumeChange = { source, volume -> viewModel.setVolume(source, volume) },
                onVolumeChangeFinished = { viewModel.saveVolumes() },
                onMoveToTop = { viewModel.moveToTop(it) },
                modifier = Modifier.weight(1f)
            )

            // The play button starts whatever is switched on; with nothing on it has nothing to do.
            val canPlay = isPlaying || volumes.isNotEmpty()
            Text(
                text = if (canPlay) "" else "SELECT A SOUND",
                style = MaterialTheme.typography.labelSmall,
                color = TextMuted,
                modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
            )

            // Play/Pause button
            IconButton(
                onClick = { viewModel.togglePlayback() },
                enabled = canPlay,
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(
                        if (isPlaying) Accent.copy(alpha = 0.15f)
                        else SurfaceCard
                    )
            ) {
                Icon(
                    imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (isPlaying) "Pause" else "Play",
                    tint = when {
                        isPlaying -> Accent
                        canPlay -> TextPrimary
                        else -> TextMuted
                    },
                    modifier = Modifier.size(32.dp)
                )
            }

            // Volume and sleep timer
            Column(
                modifier = Modifier
                    .widthIn(max = 560.dp)
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                val sliderColors = SliderDefaults.colors(
                    thumbColor = Accent,
                    activeTrackColor = Accent,
                    inactiveTrackColor = TextMuted.copy(alpha = 0.3f),
                    activeTickColor = Color.Transparent,
                    inactiveTickColor = Color.Transparent
                )
                if (alarmVolumeRange.last > alarmVolumeRange.first) {
                    ControlRow(
                        icon = Icons.AutoMirrored.Filled.VolumeUp,
                        description = "Alarm volume",
                        label = "$alarmVolume/${alarmVolumeRange.last}"
                    ) {
                        Slider(
                            value = alarmVolume.toFloat(),
                            onValueChange = { viewModel.setAlarmVolume(it.roundToInt()) },
                            valueRange = alarmVolumeRange.first.toFloat()..alarmVolumeRange.last.toFloat(),
                            steps = alarmVolumeRange.last - alarmVolumeRange.first - 1,
                            colors = sliderColors,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                val timerSeconds = remainingSeconds ?: (timerMinutes * 60)
                ControlRow(
                    icon = Icons.Filled.Timer,
                    description = "Sleep timer",
                    label = if (timerSeconds > 0) formatTime(timerSeconds) else "\u221E"
                ) {
                    Slider(
                        value = timerSeconds / 60f / TIMER_STEP_MINUTES,
                        onValueChange = {
                            viewModel.setTimer(it.roundToInt() * TIMER_STEP_MINUTES)
                        },
                        valueRange = 0f..(MAX_TIMER_MINUTES / TIMER_STEP_MINUTES).toFloat(),
                        steps = MAX_TIMER_MINUTES / TIMER_STEP_MINUTES - 1,
                        colors = sliderColors,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
        }
        if (showInfoDialog) {
            AlertDialog(
                onDismissRequest = { showInfoDialog = false },
                containerColor = SurfaceElevated,
                titleContentColor = TextPrimary,
                textContentColor = TextSecondary,
                title = { Text("About SleepyTone") },
                text = { Text("SleepyTone is a minimal ambient noise app. No data is collected. For privacy info, see the app listing.") },
                confirmButton = {
                    TextButton(onClick = { showInfoDialog = false }) {
                        Text("OK", color = Accent)
                    }
                }
            )
        }
    }
}

/** One labelled slider of the bottom controls: icon, slider, current value. */
@Composable
private fun ControlRow(
    icon: ImageVector,
    description: String,
    label: String,
    slider: @Composable RowScope.() -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = TextSecondary,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        slider()
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = TextSecondary,
            textAlign = TextAlign.End,
            maxLines = 1,
            softWrap = false,
            modifier = Modifier.width(72.dp)
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun SoundGrid(
    sources: List<SoundSource>,
    volumes: Map<SoundSource, Float>,
    savedVolumes: Map<String, Float>,
    onToggle: (SoundSource) -> Unit,
    onVolumeChange: (SoundSource, Float) -> Unit,
    onVolumeChangeFinished: () -> Unit,
    onMoveToTop: (SoundSource) -> Unit,
    modifier: Modifier = Modifier
) {
    LazyVerticalGrid(
        // Two columns on a phone, as many as fit on a tablet.
        columns = GridCells.Adaptive(minSize = 140.dp),
        contentPadding = PaddingValues(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier.fillMaxWidth()
    ) {
        items(sources, key = { it.key }) { source ->
            val isActive = volumes.containsKey(source)
            val volume = if (isActive) volumes[source]!! else (savedVolumes[source.key] ?: 0f)
            val tileShape = RoundedCornerShape(12.dp)

            // Active: source color at 20% over card surface; inactive: plain card surface
            val tileBg = if (isActive)
                source.color.copy(alpha = 0.20f).compositeOver(SurfaceCard)
            else
                SurfaceCard

            val borderColor = if (isActive)
                source.color.copy(alpha = 0.5f)
            else
                Color.Transparent

            Box(
                modifier = Modifier
                    .aspectRatio(2.5f)
                    .clip(tileShape)
                    .background(tileBg)
                    .border(
                        width = 1.dp,
                        color = borderColor,
                        shape = tileShape
                    )
                    .combinedClickable(
                        onClick = { onToggle(source) },
                        onLongClick = { onMoveToTop(source) }
                    )
            ) {
                // Background icon filling the tile
                Icon(
                    imageVector = source.icon,
                    contentDescription = null,
                    tint = source.color.copy(alpha = if (isActive) 0.6f else 0.25f),
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer { scaleX = 1.4f; scaleY = 1.4f }
                        .padding(4.dp)
                )
                // Translucent overlay with controls
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(SurfaceCard.copy(alpha = 0.45f))
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Bottom
                ) {
                    Text(
                        text = source.displayName.uppercase(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (isActive) source.color else TextSecondary,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.weight(1f))
                    Slider(
                        value = volume,
                        onValueChange = { onVolumeChange(source, it) },
                        onValueChangeFinished = onVolumeChangeFinished,
                        valueRange = 0f..1f,
                        modifier = Modifier.fillMaxWidth().height(24.dp),
                        colors = SliderDefaults.colors(
                            thumbColor = if (isActive) source.color else TextMuted,
                            activeTrackColor = if (isActive) source.color else TextMuted,
                            inactiveTrackColor = TextMuted.copy(alpha = 0.2f)
                        )
                    )
                }
            }
        }
    }
}
