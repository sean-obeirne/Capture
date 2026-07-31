package com.capture.app.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.capture.app.CaptureViewModel
import com.capture.app.R
import com.capture.app.RecordingState
import com.capture.app.ui.theme.CaptureTheme

/**
 * Capture's single screen.
 *
 * Layout (top → bottom, vertically centered):
 *  1. Elapsed-time timer  – visible only while recording
 *  2. Large circular Record / Stop button
 *  3. Status text / transcript card / error message
 */
@Composable
fun CaptureScreen(
    modifier: Modifier = Modifier,
    viewModel: CaptureViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val elapsedSeconds by viewModel.elapsedSeconds.collectAsStateWithLifecycle()
    val liveTranscript by viewModel.liveTranscript.collectAsStateWithLifecycle()
    val context = LocalContext.current

    // Permission launcher – requests RECORD_AUDIO and starts recording if granted.
    // If the user denies it (including "Don't ask again"), show a message pointing
    // them to Settings instead of silently doing nothing.
    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        if (isGranted) {
            viewModel.startRecording()
        } else {
            Toast.makeText(
                context,
                context.getString(R.string.permission_needed),
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    fun onRecordButtonTapped() {
        when (state) {
            is RecordingState.Idle,
            is RecordingState.Done,
            is RecordingState.Error -> {
                viewModel.reset()
                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                    == PackageManager.PERMISSION_GRANTED
                ) {
                    viewModel.startRecording()
                } else {
                    permissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
            is RecordingState.Recording -> viewModel.stopRecording()
            else -> Unit
        }
    }

    Scaffold(modifier = modifier) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // ── Timer ──────────────────────────────────────────────────────
            AnimatedVisibility(
                visible = state is RecordingState.Recording,
                enter = fadeIn(),
                exit = fadeOut(),
            ) {
                Text(
                    text = formatElapsed(elapsedSeconds),
                    style = MaterialTheme.typography.displayMedium,
                    modifier = Modifier.padding(bottom = 32.dp),
                )
            }

            // ── Record / Stop button ───────────────────────────────────────
            val isRecording = state is RecordingState.Recording
            val buttonLabel = stringResource(
                if (isRecording) R.string.cd_stop else R.string.cd_record
            )
            RecordButton(
                isRecording = isRecording,
                isEnabled = state !is RecordingState.Transcribing,
                contentDescription = buttonLabel,
                onClick = ::onRecordButtonTapped,
            )

            Spacer(modifier = Modifier.height(40.dp))

            // ── Status / transcript area ───────────────────────────────────
            when (val currentState = state) {
                is RecordingState.Idle -> {
                    Text(
                        text = stringResource(R.string.hint_tap_to_record),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                is RecordingState.Recording -> {
                    Text(
                        text = stringResource(R.string.status_recording),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    if (liveTranscript.isNotBlank()) {
                        Spacer(modifier = Modifier.height(16.dp))
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = liveTranscript,
                                style = MaterialTheme.typography.bodyLarge,
                                textAlign = TextAlign.Start,
                                modifier = Modifier
                                    .padding(16.dp)
                                    .heightIn(max = 260.dp)
                                    .verticalScroll(rememberScrollState()),
                            )
                        }
                    }
                }

                is RecordingState.Transcribing -> {
                    CircularProgressIndicator(modifier = Modifier.size(36.dp))
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = stringResource(R.string.status_transcribing),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                    if (liveTranscript.isNotBlank()) {
                        Spacer(modifier = Modifier.height(16.dp))
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = liveTranscript,
                                style = MaterialTheme.typography.bodyLarge,
                                textAlign = TextAlign.Start,
                                modifier = Modifier
                                    .padding(16.dp)
                                    .heightIn(max = 260.dp)
                                    .verticalScroll(rememberScrollState()),
                            )
                        }
                    }
                }

                is RecordingState.Done -> {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            text = currentState.transcript,
                            style = MaterialTheme.typography.bodyLarge,
                            textAlign = TextAlign.Start,
                            modifier = Modifier
                                .padding(16.dp)
                                .verticalScroll(rememberScrollState()),
                        )
                    }
                    Spacer(modifier = Modifier.height(16.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { copyToClipboard(context, currentState.transcript) }) {
                            Text(stringResource(R.string.action_copy))
                        }
                        TextButton(onClick = { viewModel.reset() }) {
                            Text(stringResource(R.string.action_record_again))
                        }
                    }
                }

                is RecordingState.Error -> {
                    Text(
                        text = currentState.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    TextButton(onClick = { viewModel.reset() }) {
                        Text(stringResource(R.string.action_try_again))
                    }
                }
            }
        }
    }
}

/**
 * The large circular button at the heart of Capture's UI.
 *
 * - **Idle / Done / Error**: shows as a primary-coloured circle → "tap to record"
 * - **Recording**: turns red and gently pulses to signal an active session
 * - **Transcribing**: disabled so the user can't accidentally restart mid-result
 */
@Composable
private fun RecordButton(
    isRecording: Boolean,
    isEnabled: Boolean,
    contentDescription: String,
    onClick: () -> Unit,
) {
    // Subtle pulse animation while recording so the user knows Capture is alive.
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseScale by infiniteTransition.animateFloat(
        initialValue = 1f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 700, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "pulseScale",
    )

    Button(
        onClick = onClick,
        enabled = isEnabled,
        shape = CircleShape,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (isRecording) MaterialTheme.colorScheme.error
            else MaterialTheme.colorScheme.primary,
        ),
        modifier = Modifier
            .size(140.dp)
            .scale(if (isRecording) pulseScale else 1f)
            .semantics { this.contentDescription = contentDescription },
    ) {
        // Intentionally empty – the shape and colour communicate everything.
    }
}

/** Copies [text] to the system clipboard and shows a brief confirmation toast. */
private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    val label = context.getString(R.string.clipboard_label)
    clipboard.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, R.string.toast_copied, Toast.LENGTH_SHORT).show()
}

/** Formats an elapsed-second count as MM:SS (e.g. "03:07"). */
private fun formatElapsed(totalSeconds: Int): String {
    val minutes = totalSeconds / 60
    val seconds = totalSeconds % 60
    return "%02d:%02d".format(minutes, seconds)
}

// ── Previews ──────────────────────────────────────────────────────────────────

@Preview(showBackground = true)
@Composable
private fun PreviewIdle() {
    CaptureTheme { CaptureScreen() }
}
