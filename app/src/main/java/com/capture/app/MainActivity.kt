package com.capture.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import com.capture.app.ui.CaptureScreen
import com.capture.app.ui.theme.CaptureTheme

/**
 * Capture's single activity. It sets up the edge-to-edge display and hands off
 * the entire UI to Jetpack Compose. One Activity, one screen – that's all Capture needs.
 */
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            CaptureTheme {
                CaptureScreen(modifier = Modifier.fillMaxSize())
            }
        }
    }
}
