package com.changyow.mediadler.data.api

import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread
import okio.buffer
import okio.source

internal class ApiTestServer {
    data class Request(val route: String, val headers: Map<String, String>, val body: ByteArray)
    data class Reply(val status: Int, val body: String, val location: String? = null)

    private val socket = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
    private var worker: Thread? = null
    val baseUrl = "http://127.0.0.1:${socket.localPort}/v1"
    val requests = ConcurrentLinkedQueue<Request>()

    fun start(respond: (Request) -> Reply?) {
        worker = thread(isDaemon = true) {
            try {
                while (!socket.isClosed) socket.accept().use { client ->
                    client.soTimeout = 3000
                    val input = client.source().buffer()
                    val route = input.readUtf8LineStrict().substringBeforeLast(' ')
                    val headers = mutableMapOf<String, String>()
                    while (true) {
                        val line = input.readUtf8LineStrict()
                        if (line.isEmpty()) break
                        headers[line.substringBefore(':').lowercase()] = line.substringAfter(':').trim()
                    }
                    val body = input.readByteArray(headers["content-length"]?.toLong() ?: 0L)
                    val request = Request(route, headers, body)
                    requests.add(request)
                    val reply = respond(request) ?: return@use
                    val payload = reply.body.toByteArray()
                    val head = buildString {
                        append("HTTP/1.1 ${reply.status} Test\r\nContent-Length: ${payload.size}\r\n")
                        reply.location?.let { append("Location: $it\r\n") }
                        append("Connection: close\r\n\r\n")
                    }
                    client.getOutputStream().apply {
                        write(head.toByteArray())
                        write(payload)
                    }
                }
            } catch (error: SocketException) {
                if (!socket.isClosed) throw error
            }
        }
    }

    fun stop() {
        socket.close()
        worker?.join(4000)
    }
}
