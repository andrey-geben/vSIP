package ru.andreygeben.vsip.lan

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * Клиент минимального LAN-протокола.
 * Транспорт не шифруется, но передаваемые коды подписаны ключом
 * устройства и проверяются через SignalingCodec.
 */
object LanSignalingClient {
    private const val CONNECT_TIMEOUT_MS = 5_000
    private const val READ_TIMEOUT_MS = 20_000

    suspend fun fetchOffer(host: String, port: Int): String =
        withContext(Dispatchers.IO) {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                socket.soTimeout = READ_TIMEOUT_MS
                val input = DataInputStream(socket.getInputStream().buffered())
                val output = DataOutputStream(socket.getOutputStream().buffered())
                output.writeUTF("OFFER")
                output.flush()
                val code = input.readUTF()
                if (code.isBlank()) {
                    error("Устройство не готово принять подключение")
                }
                code
            }
        }

    suspend fun submitAnswer(
        host: String,
        port: Int,
        answerCode: String,
    ): Boolean = withContext(Dispatchers.IO) {
        Socket().use { socket ->
            socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
            socket.soTimeout = READ_TIMEOUT_MS
            val input = DataInputStream(socket.getInputStream().buffered())
            val output = DataOutputStream(socket.getOutputStream().buffered())
            output.writeUTF("ANSWER")
            output.writeUTF(answerCode)
            output.flush()
            input.readUTF() == "OK"
        }
    }
}
