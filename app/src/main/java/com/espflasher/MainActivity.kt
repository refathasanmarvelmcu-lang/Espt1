package com.espflasher

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

private data class CompileError(
    val line: Int,
    val col: Int,
    val message: String
)

private data class CompileResult(
    val ok: Boolean,
    val errors: List<CompileError>,
    val binUrl: String?,
    val rawLog: String
)

class MainActivity : ComponentActivity() {
    private var usbLabelState by mutableStateOf("USB Disconnected")

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            usbLabelState = detectUsbChip()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usbLabelState = detectUsbChip()

        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            registerReceiver(usbReceiver, filter)
        }

        val prefs = getSharedPreferences("esp_ide_prefs", Context.MODE_PRIVATE)
        val sketchDir = File(filesDir, "sketches").apply { mkdirs() }

        setContent {
            val scope = rememberCoroutineScope()
            var sketchName by remember { mutableStateOf("boat_esp32") }
            var editorValue by remember {
                mutableStateOf(
                    TextFieldValue(
                        """
                        void setup() {
                          Serial.begin(115200);
                        }
                        void loop() {
                          delay(1000);
                        }
                        """.trimIndent()
                    )
                )
            }
            var savedFiles by remember { mutableStateOf(listSketches(sketchDir)) }
            var errors by remember { mutableStateOf<List<CompileError>>(emptyList()) }
            var statusLog by remember { mutableStateOf("Ready") }
            var binReady by remember { mutableStateOf(false) }
            var compiling by remember { mutableStateOf(false) }
            var showSettings by remember { mutableStateOf(false) }
            var showSketches by remember { mutableStateOf(false) }

            var compilerUrl by remember { mutableStateOf(prefs.getString("compiler_url", "") ?: "") }
            var compilerToken by remember { mutableStateOf(prefs.getString("compiler_token", "") ?: "") }
            var boardFqbn by remember { mutableStateOf(prefs.getString("board_fqbn", "esp32:esp32:esp32") ?: "esp32:esp32:esp32") }

            MaterialTheme(colorScheme = darkColorScheme()) {
                if (showSettings) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xFF0D141D))
                            .systemBarsPadding()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text("Cloud Compiler Settings", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                        OutlinedTextField(
                            value = compilerUrl,
                            onValueChange = { compilerUrl = it },
                            label = { Text("Compile Endpoint URL") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = compilerToken,
                            onValueChange = { compilerToken = it },
                            label = { Text("Auth Token (optional)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = boardFqbn,
                            onValueChange = { boardFqbn = it },
                            label = { Text("Board FQBN") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Button(onClick = {
                                prefs.edit()
                                    .putString("compiler_url", compilerUrl.trim())
                                    .putString("compiler_token", compilerToken.trim())
                                    .putString("board_fqbn", boardFqbn.trim())
                                    .apply()
                                showSettings = false
                            }) { Text("Save") }
                            OutlinedButton(onClick = { showSettings = false }) { Text("Cancel") }
                        }
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color(0xFF0D141D))
                            .systemBarsPadding()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xFF172230), RoundedCornerShape(10.dp))
                                .border(1.dp, Color(0xFF2E425B), RoundedCornerShape(10.dp))
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(usbLabelState, color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold, fontSize = 13.sp)
                            TextButton(onClick = { showSettings = true }) { Text("Settings") }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = sketchName,
                                onValueChange = { sketchName = it },
                                label = { Text("Sketch Name") },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            Button(onClick = {
                                val clean = sanitizeName(sketchName)
                                File(sketchDir, "$clean.ino").writeText(editorValue.text)
                                savedFiles = listSketches(sketchDir)
                                statusLog = "Saved $clean.ino"
                            }) { Text("Save") }
                            OutlinedButton(onClick = {
                                savedFiles = listSketches(sketchDir)
                                showSketches = true
                            }) { Text("Files") }
                        }

                        OutlinedTextField(
                            value = editorValue,
                            onValueChange = { editorValue = it },
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                            textStyle = LocalTextStyle.current.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 13.sp
                            ),
                            label = { Text("Code (.ino)") }
                        )

                        if (errors.isNotEmpty()) {
                            LazyColumn(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 120.dp)
                                    .background(Color(0xFF2A1215), RoundedCornerShape(8.dp))
                                    .padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                items(errors) { err ->
                                    Text(
                                        text = "${err.line}:${err.col}  ${err.message}",
                                        color = Color(0xFFFCA5A5),
                                        fontFamily = FontFamily.Monospace,
                                        fontSize = 12.sp,
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable {
                                                val offset = lineColToOffset(editorValue.text, err.line, err.col)
                                                editorValue = editorValue.copy(selection = TextRange(offset))
                                            }
                                            .padding(vertical = 2.dp)
                                    )
                                }
                            }
                        }

                        Text(statusLog, color = Color(0xFFCBD5E1), fontSize = 12.sp)

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                enabled = !compiling,
                                onClick = {
                                    if (compilerUrl.isBlank()) {
                                        statusLog = "Settings-এ Compile Endpoint URL দিন।"
                                        return@Button
                                    }
                                    compiling = true
                                    binReady = false
                                    errors = emptyList()
                                    statusLog = "Compiling..."
                                    scope.launch {
                                        val res = postCompile(
                                            endpoint = compilerUrl.trim(),
                                            token = compilerToken.trim(),
                                            fqbn = boardFqbn.trim(),
                                            code = editorValue.text
                                        )
                                        compiling = false
                                        if (res.ok) {
                                            binReady = true
                                            statusLog = "Compile OK. Ready to Flash."
                                        } else {
                                            errors = res.errors
                                            statusLog = if (res.errors.isNotEmpty()) {
                                                "Compile failed (${res.errors.size} errors)"
                                            } else {
                                                res.rawLog.ifBlank { "Compile failed" }
                                            }
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text(if (compiling) "Compiling..." else "Compile") }

                            Button(
                                enabled = binReady && !compiling && usbLabelState != "USB Disconnected",
                                onClick = {
                                    statusLog = "Flash hook ready: connect ESP32 ROM bootloader chunk writer here."
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text("Flash") }
                        }
                    }
                }

                if (showSketches) {
                    AlertDialog(
                        onDismissRequest = { showSketches = false },
                        title = { Text("Saved Sketches") },
                        text = {
                            if (savedFiles.isEmpty()) {
                                Text("No saved .ino files yet.")
                            } else {
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    savedFiles.forEach { file ->
                                        Text(
                                            text = file.name,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable {
                                                    sketchName = file.nameWithoutExtension
                                                    editorValue = TextFieldValue(file.readText())
                                                    showSketches = false
                                                }
                                                .padding(6.dp)
                                        )
                                    }
                                }
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = { showSketches = false }) { Text("Close") }
                        }
                    )
                }
            }
        }
    }

    private fun detectUsbChip(): String {
        val manager = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return "USB Disconnected"
        val device: UsbDevice = manager.deviceList.values.firstOrNull() ?: return "USB Disconnected"
        val chip = when (device.vendorId) {
            0x1A86 -> "CH340"
            0x10C4 -> "CP2102"
            0x0403 -> "FTDI"
            0x303A -> "ESP32-USB"
            else -> "VID:${device.vendorId.toString(16).uppercase()}"
        }
        val name = device.productName?.takeIf { it.isNotBlank() } ?: "ESP32 Serial"
        return "$name ($chip)"
    }

    override fun onDestroy() {
        try { unregisterReceiver(usbReceiver) } catch (_: Exception) {}
        super.onDestroy()
    }
}

private fun sanitizeName(raw: String): String {
    val cleaned = raw.trim().replace(Regex("[^A-Za-z0-9_-]"), "_")
    return cleaned.ifBlank { "sketch" }
}

private fun listSketches(dir: File): List<File> =
    dir.listFiles { f -> f.isFile && f.extension == "ino" }?.sortedBy { it.name.lowercase() }.orEmpty()

private fun lineColToOffset(text: String, line: Int, col: Int): Int {
    val lines = text.split('\n')
    val targetLine = (line - 1).coerceIn(0, (lines.size - 1).coerceAtLeast(0))
    var offset = 0
    for (i in 0 until targetLine) offset += lines[i].length + 1
    val targetCol = (col - 1).coerceIn(0, lines.getOrElse(targetLine) { "" }.length)
    return (offset + targetCol).coerceIn(0, text.length)
}

private suspend fun postCompile(
    endpoint: String,
    token: String,
    fqbn: String,
    code: String
): CompileResult = withContext(Dispatchers.IO) {
    try {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000
            readTimeout = 60000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (token.isNotBlank()) setRequestProperty("Authorization", "Bearer $token")
        }
        val payload = JSONObject().apply {
            put("fqbn", fqbn)
            put("code", code)
        }.toString()
        conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }

        val codeResp = conn.responseCode
        val body = (if (codeResp in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.use { it.readText() }.orEmpty()

        val json = JSONObject(body)
        val ok = json.optBoolean("ok", false)
        val binUrl = json.optString("bin_url").takeIf { it.isNotBlank() }
        val errs = mutableListOf<CompileError>()
        val arr: JSONArray? = json.optJSONArray("errors")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                errs.add(
                    CompileError(
                        line = item.optInt("line", 1),
                        col = item.optInt("col", 1),
                        message = item.optString("message", "Compile error")
                    )
                )
            }
        }
        CompileResult(ok = ok, errors = errs, binUrl = binUrl, rawLog = body.take(300))
    } catch (e: Exception) {
        CompileResult(ok = false, errors = emptyList(), binUrl = null, rawLog = e.message ?: "Network error")
    }
}
