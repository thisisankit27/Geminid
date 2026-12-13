package com.geminid.hunter.lab

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch

/**
 * Hardware Lab: measures what exposure range the camera really delivers. Can be started from
 * adb with `--ez autorun true` (the camera permission must already be granted).
 */
class LabActivity : ComponentActivity() {
    private val lines = mutableStateListOf<String>()
    private val running = mutableStateOf(false)

    private var sweepMode = false

    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) runProbe() else lines += "Camera permission denied"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            Column(Modifier.fillMaxSize().background(Color.Black).padding(16.dp)) {
                Text(
                    "Measures what this camera really delivers. Keep the phone still, pointed at a steady, dimly lit scene. " +
                        "The linearity sweep sets the longest sub-exposure the app uses.",
                    color = Color(0xFF7F8FAD), fontSize = 12.sp,
                )
                Button(enabled = !running.value, onClick = { start(sweep = true) }) { Text("Run linearity sweep (≈2 min)") }
                Button(enabled = !running.value, onClick = { start(sweep = false) }) { Text("Run vendor-tag exposure probe (≈3 min)") }
                LazyColumn {
                    items(lines) {
                        Text(it, color = Color(0xFF2ECC8F), fontFamily = FontFamily.Monospace, fontSize = 11.sp)
                    }
                }
            }
        }
        if (intent.getBooleanExtra("autorun", false)) start(intent.getBooleanExtra("sweep", false))
    }

    private fun start(sweep: Boolean) {
        sweepMode = sweep
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            runProbe()
        } else {
            permission.launch(Manifest.permission.CAMERA)
        }
    }

    private fun runProbe() {
        if (running.value) return
        running.value = true
        lifecycleScope.launch {
            val probe = ExposureProbe(this@LabActivity) { line ->
                Log.i(ExposureProbe.TAG, line)
                runOnUiThread { lines += line }
            }
            if (sweepMode) {
                probe.sweep(iso = intent.getIntExtra("iso", 400))
            } else probe.run(
                iso = intent.getIntExtra("iso", 100),
                variants = intent.getStringExtra("variants")?.split(","),
            )
            running.value = false
        }
    }
}
