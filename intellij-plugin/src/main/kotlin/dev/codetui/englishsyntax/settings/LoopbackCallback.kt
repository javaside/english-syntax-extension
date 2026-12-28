package dev.codetui.englishsyntax.settings

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder

/** Bind before opening the browser. No wildcard address, port sharing or HTTP server logs. */
internal class LoopbackCallback(port: Int = 0) : AutoCloseable {
  private val server = ServerSocket().apply {
    try {
      reuseAddress = false
      soTimeout = 150
      bind(InetSocketAddress("127.0.0.1", port))
    } catch (e: Exception) {
      close()
      throw e
    }
  }
  val uri = URI("http://127.0.0.1:${server.localPort}/oauth/callback")
  override fun close() = server.close()

  suspend fun await(state: String, timeoutMs: Long = 180_000): String = use {
    withContext(Dispatchers.IO) {
      withTimeout(timeoutMs) {
        var outcome: Result<String>? = null
        while (outcome == null) {
          currentCoroutineContext().ensureActive()
          val socket = try { server.accept() } catch (_: SocketTimeoutException) { continue }
          socket.use {
            outcome = try { read(it, state) } catch (_: IOException) { null } catch (_: IllegalArgumentException) { null }
            val status = if (outcome == null) "400 Bad Request" else "200 OK"
            val response = "HTTP/1.1 $status\r\nConnection: close\r\nCache-Control: no-store\r\n" +
              "Referrer-Policy: no-referrer\r\nContent-Type: text/plain\r\n\r\nReturn to IDEA."
            runCatching { it.getOutputStream().write(response.toByteArray()) }
          }
        }
        checkNotNull(outcome).getOrThrow()
      }
    }
  }

  private suspend fun read(socket: Socket, state: String): Result<String>? {
    socket.soTimeout = 350
    val input = socket.getInputStream().buffered()
    val header = StringBuilder()
    while (!header.endsWith("\r\n\r\n")) {
      currentCoroutineContext().ensureActive()
      if (header.length >= 8192) return null
      val byte = input.read()
      if (byte !in 32..126 && byte != 13 && byte != 10) return null
      header.append(byte.toChar())
    }
    val lines = header.dropLast(4).split("\r\n")
    val request = lines.first().split(' ')
    if (request.size != 3 || request[0] != "GET" || request[2] != "HTTP/1.1") return null
    val headers = lines.drop(1)
    if (headers.any { !it.substringBefore(':').matches(Regex("[A-Za-z0-9-]+")) || ':' !in it }) return null
    val host = headers.singleOrNull { it.startsWith("Host:", true) } ?: return null
    if (host.substringAfter(':').trim() != uri.authority) return null
    val target = request[1]
    if (!target.startsWith("${uri.path}?") || '#' in target) return null
    fun decode(value: String) = URLDecoder.decode(value, Charsets.UTF_8)
    val params = target.substringAfter('?').split('&').groupBy(
      { decode(it.substringBefore('=')) }, { decode(it.substringAfter('=', "")) },
    )
    if (params["state"] != listOf(state)) return null
    if ("error" in params) {
      if ("code" in params || params["error"]?.singleOrNull().isNullOrBlank()) return null
      return Result.failure(IllegalStateException("授权未完成"))
    }
    val code = params["code"]?.singleOrNull()?.takeIf { it.isNotBlank() } ?: return null
    return Result.success(code)
  }
}
