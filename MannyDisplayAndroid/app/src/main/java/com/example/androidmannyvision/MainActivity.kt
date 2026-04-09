package com.example.androidmannyvision

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.androidmannyvision.ui.theme.AndroidMannyVisionTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.IOException
import kotlin.jvm.Volatile

class MainActivity : ComponentActivity() {

    private val streamScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var decoder: DecoderRenderer

    /** Current client; stale instances ignore callbacks via reference check. Volatile for IO-thread reads. */
    @Volatile
    private var frameClient: FrameClient? = null

    private val colorStrategyState = mutableStateOf(DecoderColorStrategy.VUI_709_LIMITED)

    private val statusState = mutableStateOf("Disconnected")
    private val connectedState = mutableStateOf(false)
    private val streamDetailState = mutableStateOf("")

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pktCodecConfig = 0
    private var pktVideo = 0
    private var pktResize = 0

    /** [SurfaceHolder] from video [SurfaceView]; surface is owned by the view — do not [Surface.release]. */
    private var videoSurfaceHolder: SurfaceHolder? = null

    /** Last stream (SPS) dimensions; re-applied on [SurfaceHolder.Callback.surfaceChanged]. */
    private var streamCodedWidth = 0
    private var streamCodedHeight = 0

    private val streamStatsRunnable = Runnable {
        streamDetailState.value =
            "MDSP: 0x01=$pktCodecConfig  0x02=$pktVideo  0x03=$pktResize" +
                if (pktVideo > 0 && pktCodecConfig == 0) " — no codec config; Mac must send 0x01 (SPS/PPS) before frames" else ""
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        decoder = DecoderRenderer(onError = { e ->
            runOnUiThread {
                statusState.value = "Decoder error: ${e.message ?: e.javaClass.simpleName}"
            }
        })
        decoder.colorStrategy = colorStrategyState.value
        decoder.onDecoderDimensionsResolved = { w, h ->
            // DecoderRenderer runs this on the main looper before MediaCodec.configure — do not nest
            // another post here or CountDownLatch returns before buffer size + Surface are ready.
            try {
                streamCodedWidth = w
                streamCodedHeight = h
                val holder = videoSurfaceHolder
                if (holder == null) {
                    Log.w("MannyDisplay", "Decoder dimensions $w×$h but no SurfaceView holder yet")
                    decoder.bindOutputSurface(null)
                } else {
                    try {
                        holder.setFixedSize(w, h)
                    } catch (e: Exception) {
                        Log.w("MannyDisplay", "setFixedSize: ${e.message}")
                    }
                    decoder.bindOutputSurface(holder.surface)
                    Log.i(
                        "MannyDisplay",
                        "SurfaceView setFixedSize ${w}x${h} + bind holder.surface for configure"
                    )
                }
            } catch (e: Exception) {
                Log.w("MannyDisplay", "setDefaultBufferSize failed: ${e.message}")
            }
        }
        setContent {
            AndroidMannyVisionTheme {
                val status by statusState
                val connected by connectedState
                val streamDetail by streamDetailState
                val colorStrategy by colorStrategyState
                var host by rememberSaveable { mutableStateOf("192.168.1.134") }
                var portText by rememberSaveable { mutableStateOf("7823") }
                val hostFocusRequester = remember { FocusRequester() }
                val portFocusRequester = remember { FocusRequester() }
                val focusManager = LocalFocusManager.current
                val scheme = MaterialTheme.colorScheme
                val onSurface = scheme.onSurface
                val statusIsError =
                    status.startsWith("Error:") ||
                        status.startsWith("Decoder error:") ||
                        status.startsWith("Error ") ||
                        status == "Invalid host or port"

                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = scheme.background
                ) {
                Column(Modifier.fillMaxSize()) {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        tonalElevation = 2.dp
                    ) {
                        Column(Modifier.padding(12.dp)) {
                            Text(
                                text = "Connection",
                                style = MaterialTheme.typography.titleMedium,
                                color = onSurface
                            )
                            Text(
                                text = "Emulator: 10.0.2.2. Wi‑Fi tablet: your Mac’s LAN IP. USB + adb reverse: 127.0.0.1 (no spaces) — adb reverse tcp:7823 tcp:7823",
                                modifier = Modifier.padding(top = 4.dp, bottom = 12.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                color = onSurface
                            )
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                ConnectionTextField(
                                    value = host,
                                    onValueChange = { host = it },
                                    label = "Host (IP)",
                                    modifier = Modifier.weight(1f),
                                    placeholder = "e.g. 10.0.2.2",
                                    imeAction = ImeAction.Next,
                                    focusRequester = hostFocusRequester,
                                    keyboardActions = KeyboardActions(
                                        onNext = { portFocusRequester.requestFocus() }
                                    )
                                )
                                ConnectionTextField(
                                    value = portText,
                                    onValueChange = { portText = it.filter { ch -> ch.isDigit() } },
                                    label = "Port",
                                    modifier = Modifier.width(132.dp),
                                    keyboardType = KeyboardType.Number,
                                    placeholder = "e.g. 7823",
                                    imeAction = ImeAction.Done,
                                    focusRequester = portFocusRequester,
                                    keyboardActions = KeyboardActions(
                                        onDone = { focusManager.clearFocus() }
                                    )
                                )
                            }
                        }
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Button(
                            onClick = { connect(host, portText) },
                            enabled = !connected,
                            modifier = Modifier.weight(1f)
                        ) { Text("Connect") }
                        OutlinedButton(
                            onClick = { disconnect() },
                            enabled = connected,
                            modifier = Modifier.weight(1f)
                        ) { Text("Disconnect") }
                    }
                    OutlinedButton(
                        onClick = {
                            val next = DecoderColorStrategy.next(colorStrategy)
                            colorStrategyState.value = next
                            decoder.colorStrategy = next
                            decoder.reinitDecoderWithCurrentStrategy()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text("Decode color → ${colorStrategy.label}")
                    }
                    OutlinedButton(
                        onClick = {
                            colorStrategyState.value = DecoderColorStrategy.SOFTWARE_GOOGLE_RAW
                            decoder.colorStrategy = DecoderColorStrategy.SOFTWARE_GOOGLE_RAW
                            decoder.reinitDecoderWithCurrentStrategy()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text("Safe decode: SW Google + raw SPS")
                    }
                    Text(
                        text = "Default: 709 VUI limited in SPS (fixes VT “unspecified matrix” green cast). " +
                            "Raw SPS if you need untouched encoder NALs. Safe decode = SW Google + raw (High → HW).",
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 0.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = onSurface
                    )
                    if (statusIsError) {
                        Surface(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                            shape = RoundedCornerShape(10.dp),
                            color = scheme.errorContainer
                        ) {
                            Text(
                                text = status,
                                modifier = Modifier.padding(12.dp),
                                style = MaterialTheme.typography.bodyLarge,
                                color = scheme.onErrorContainer
                            )
                        }
                    } else {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                            Text(
                                text = status,
                                style = MaterialTheme.typography.bodyLarge,
                                color = onSurface
                            )
                            if (streamDetail.isNotEmpty()) {
                                Text(
                                    text = streamDetail,
                                    modifier = Modifier.padding(top = 6.dp),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = onSurface
                                )
                            }
                        }
                    }
                    // SurfaceView: dedicated Surface pipeline (often correct colors on QCOM vs TextureView OES).
                    // Do not clip with RoundedCornerShape — can blank the layer.
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .padding(horizontal = 8.dp, vertical = 4.dp)
                            .background(Color.Black)
                    ) {
                        AndroidView(
                            factory = { ctx ->
                                SurfaceView(ctx).apply {
                                    layoutParams = ViewGroup.LayoutParams(
                                        ViewGroup.LayoutParams.MATCH_PARENT,
                                        ViewGroup.LayoutParams.MATCH_PARENT
                                    )
                                    holder.addCallback(object : SurfaceHolder.Callback {
                                        override fun surfaceCreated(holder: SurfaceHolder) {
                                            Log.i("MannyDisplay", "SurfaceView surfaceCreated")
                                            videoSurfaceHolder = holder
                                            decoder.bindOutputSurface(null)
                                        }

                                        override fun surfaceChanged(
                                            holder: SurfaceHolder,
                                            format: Int,
                                            width: Int,
                                            height: Int
                                        ) {
                                            Log.i(
                                                "MannyDisplay",
                                                "SurfaceView surfaceChanged ${width}x${height}"
                                            )
                                            if (streamCodedWidth > 0 && streamCodedHeight > 0) {
                                                try {
                                                    holder.setFixedSize(
                                                        streamCodedWidth,
                                                        streamCodedHeight
                                                    )
                                                } catch (e: Exception) {
                                                    Log.w(
                                                        "MannyDisplay",
                                                        "surfaceChanged setFixedSize: ${e.message}"
                                                    )
                                                }
                                            }
                                        }

                                        override fun surfaceDestroyed(holder: SurfaceHolder) {
                                            if (videoSurfaceHolder === holder) {
                                                videoSurfaceHolder = null
                                            }
                                            decoder.bindOutputSurface(null)
                                            decoder.setOutputSurface(null)
                                            streamCodedWidth = 0
                                            streamCodedHeight = 0
                                        }
                                    })
                                }
                            },
                            modifier = Modifier.fillMaxSize()
                        )
                    }
                }
                }
            }
        }
    }

    private fun connect(host: String, portText: String) {
        val h = host.trim()
        val port = portText.trim().toIntOrNull()
        if (h.isBlank() || port == null || port !in 1..65535) {
            statusState.value = "Invalid host or port"
            return
        }
        disconnect()
        mainHandler.removeCallbacks(streamStatsRunnable)
        statusState.value = "Connecting…"
        decoder.resetStreamStateThenRun {
            try {
                pktCodecConfig = 0
                pktVideo = 0
                pktResize = 0
                streamDetailState.value = ""
                lateinit var client: FrameClient
                client = FrameClient(
                    scope = streamScope,
                    onPacket = { pkt ->
                        if (frameClient !== client) return@FrameClient
                        when (pkt.type) {
                            MdspTypes.CODEC_CONFIG -> {
                                pktCodecConfig++
                                decoder.submitCodecConfig(pkt.payload)
                            }
                            MdspTypes.VIDEO_FRAME -> {
                                pktVideo++
                                decoder.submitFrame(pkt.payload)
                            }
                            MdspTypes.RESIZE -> {
                                pktResize++
                                decoder.submitResize(pkt.payload)
                            }
                            else -> Unit
                        }
                        mainHandler.removeCallbacks(streamStatsRunnable)
                        mainHandler.postDelayed(streamStatsRunnable, 120)
                    },
                    onError = { e ->
                        runOnUiThread {
                            if (frameClient !== client) return@runOnUiThread
                            connectedState.value = false
                            statusState.value = networkErrorMessage(e)
                        }
                    },
                    onConnectedChange = { c ->
                        runOnUiThread {
                            if (frameClient !== client) return@runOnUiThread
                            connectedState.value = c
                            if (c) {
                                statusState.value = "Streaming"
                                mainHandler.removeCallbacks(streamStatsRunnable)
                                mainHandler.post(streamStatsRunnable)
                            } else {
                                val s = statusState.value
                                if (!s.startsWith("Error:") &&
                                    !s.startsWith("Decoder error:") &&
                                    !s.startsWith("Error ")
                                ) {
                                    statusState.value = "Disconnected"
                                }
                            }
                        }
                    }
                )
                frameClient = client
                client.connect(h, port)
            } catch (e: Exception) {
                Log.e("MannyDisplay", "connect setup failed", e)
                statusState.value = networkErrorMessage(e)
                connectedState.value = false
            }
        }
    }

    private fun disconnect() {
        frameClient?.disconnect()
        frameClient = null
        mainHandler.removeCallbacks(streamStatsRunnable)
        streamDetailState.value = ""
        pktCodecConfig = 0
        pktVideo = 0
        pktResize = 0
        connectedState.value = false
        statusState.value = "Disconnected"
    }

    override fun onDestroy() {
        disconnect()
        decoder.bindOutputSurface(null)
        videoSurfaceHolder = null
        decoder.onDecoderDimensionsResolved = null
        decoder.release()
        streamScope.cancel()
        super.onDestroy()
    }

    private fun networkErrorMessage(e: Throwable): String {
        val raw = e.message?.trim().orEmpty()
        val typeName = e.javaClass.simpleName
        // Some Android builds put only the IP (or host) in the message with no reason text.
        val bareIpv4 = raw.matches(Regex("^\\d{1,3}(\\.\\d{1,3}){3}$"))
        val detail = when {
            raw.isEmpty() -> typeName
            bareIpv4 -> "$typeName (could not reach $raw)"
            else -> raw
        }
        val hint = when {
            e is java.net.UnknownHostException ->
                " Host lookup failed — remove spaces around the IP. For 127.0.0.1 over USB, run adb reverse tcp:<port> tcp:<port> with the device attached. On Wi‑Fi use your computer’s LAN IP instead."
            e is java.net.SocketTimeoutException ->
                " Timeout — wrong IP/port, firewall, or nothing listening on that TCP port."
            e is java.net.NoRouteToHostException ->
                " No route to host — check Wi‑Fi and IP."
            // ConnectException extends SocketException; some devices report only the IP as message.
            e is java.net.SocketException ->
                " Connection failed — Wi‑Fi: use your Mac’s LAN IP. USB + adb reverse: 127.0.0.1 is OK; ensure reverse is active and the sender listens on the Mac at that port (e.g. 7823)."
            e is IOException && bareIpv4 ->
                " Same as “connection refused” or unreachable host — confirm sender address/port and network."
            else -> ""
        }
        return "Error: $detail$hint"
    }
}
