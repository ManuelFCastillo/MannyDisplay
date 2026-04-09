package com.example.androidmannyvision

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import kotlin.jvm.Volatile

/**
 * TCP client: reads MDSP packets, forwards to [onPacket], answers ping with pong.
 *
 * [onPacket], [onError], and [onConnectedChange] are invoked from the IO dispatcher; consumers
 * that touch UI should post to the main thread (e.g. Activity.runOnUiThread).
 */
class FrameClient(
    private val scope: CoroutineScope,
    private val onPacket: (MdspPacket) -> Unit,
    private val onError: (Throwable) -> Unit,
    private val onConnectedChange: (Boolean) -> Unit
) {

    @Volatile
    private var socket: Socket? = null

    private var job: Job? = null

    fun connect(host: String, port: Int) {
        disconnect()
        val scopeJob = scope.coroutineContext[Job]
        if (scopeJob == null || !scopeJob.isActive) {
            onError(IllegalStateException("Stream scope is cancelled; restart the app"))
            return
        }
        job = scope.launch(Dispatchers.IO) {
            var s: Socket? = null
            try {
                s = Socket()
                socket = s
                s.tcpNoDelay = true
                // Trim so trailing spaces do not turn "127.0.0.1 " into a failed DNS lookup (UnknownHostException).
                val trimmedHost = host.trim()
                val addr = InetAddress.getByName(trimmedHost)
                s.connect(InetSocketAddress(addr, port), 15_000)
                onConnectedChange(true)
                val input = s.getInputStream()
                val output = s.getOutputStream()
                val parser = PacketParser()
                val buf = ByteArray(64 * 1024)
                while (isActive) {
                    val n = input.read(buf)
                    if (n < 0) break
                    val packets = parser.append(buf, 0, n)
                    for (pkt in packets) {
                        if (pkt.type == MdspTypes.PING) {
                            output.write(PacketParser.buildPacket(pkt.version, MdspTypes.PONG))
                            output.flush()
                        } else {
                            onPacket(pkt)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IOException) {
                if (isActive) onError(e)
            } catch (e: Exception) {
                if (isActive) onError(e)
            } finally {
                try {
                    s?.close()
                } catch (_: Exception) {
                }
                socket = null
                onConnectedChange(false)
            }
        }
    }

    fun disconnect() {
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        job?.cancel()
        job = null
    }
}
