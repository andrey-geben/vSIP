package ru.andreygeben.vsip.sip

import android.util.Log
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Минимальный SIP-регистратор для instrumentation-теста.
 * Отвечает на REGISTER 401 (digest challenge) и 200 OK.
 */
class FakeSipRegistrar(
    port: Int = 15060,
    private val realm: String = "127.0.0.1",
    private val advertisedAddress: String = "127.0.0.1",
) : Closeable {
    private val socket = DatagramSocket(null).apply {
        reuseAddress = true
        bind(
            InetSocketAddress(
                InetAddress.getByName("0.0.0.0"),
                port,
            )
        )
    }
    private val running = AtomicBoolean(true)
    private val challenged = AtomicBoolean(false)

    val registerRequests = AtomicInteger(0)
    val registrations = AtomicInteger(0)

    @Volatile
    private var contactUri: String? = null

    private val thread = Thread({ loop() }, "fake-sip-registrar").apply {
        isDaemon = true
        start()
    }

    override fun close() {
        running.set(false)
        try {
            socket.close()
        } catch (_: Exception) {
        }
        try {
            thread.join(1_000)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    private fun loop() {
        val buffer = ByteArray(65_535)
        while (running.get()) {
            try {
                val packet = DatagramPacket(buffer, buffer.size)
                socket.receive(packet)
                handle(packet)
            } catch (e: Exception) {
                if (running.get()) {
                    e.printStackTrace()
                }
            }
        }
    }

    private fun handle(packet: DatagramPacket) {
        val message = String(packet.data, 0, packet.length, Charsets.UTF_8)
        val firstLine = message.lineSequence().firstOrNull() ?: return
        Log.i(TAG, "IN ${packet.address}:${packet.port} $firstLine")
        when {
            firstLine.startsWith("REGISTER ") -> handleRegister(packet, message)
            firstLine.startsWith("SIP/2.0 200") -> handleOkResponse(packet, message)
            firstLine.startsWith("BYE ") || firstLine.startsWith("OPTIONS ") -> {
                sendResponse(
                    packet,
                    buildResponse(
                        message = message,
                        status = "200 OK",
                        extra = listOf("Server: fake-vsip"),
                    ),
                )
            }
        }
    }

    private fun handleRegister(packet: DatagramPacket, message: String) {
        val headers = parseHeaders(message)
        registerRequests.incrementAndGet()
        headers["contact"]?.firstOrNull()?.let {
            contactUri = it.trim().removeSurrounding("<", ">")
        }
        val hasAuthorization = headers["authorization"].orEmpty().isNotEmpty()
        val response = if (!hasAuthorization && challenged.compareAndSet(false, true)) {
            buildResponse(
                message = message,
                status = "401 Unauthorized",
                extra = listOf(
                    "WWW-Authenticate: Digest realm=\"$realm\", " +
                        "nonce=\"vsip-test-nonce\", algorithm=MD5, qop=\"auth\"",
                    "Server: fake-vsip",
                ),
            )
        } else {
            registrations.incrementAndGet()
            buildResponse(
                message = message,
                status = "200 OK",
                extra = buildList {
                    val contact = headers.getValue("contact").firstOrNull()
                    if (contact != null) add("Contact: $contact")
                    add("Expires: 300")
                    add("Server: fake-vsip")
                },
            )
        }
        sendResponse(packet, response)
    }

    /**
     * Отвечает ACK на 200 OK для INVITE, чтобы PJSIP перевёл
     * входящий звонок в состояние CONFIRMED.
     */
    private fun handleOkResponse(packet: DatagramPacket, message: String) {
        val headers = parseHeaders(message)
        val cseq = headers["cseq"]?.firstOrNull() ?: return
        if (!cseq.endsWith("INVITE")) return
        val contact = headers["contact"]?.firstOrNull()
            ?.trim()?.removeSurrounding("<", ">")
            ?: return
        val from = headers["from"]?.firstOrNull() ?: return
        val to = headers["to"]?.firstOrNull() ?: return
        val callId = headers["call-id"]?.firstOrNull() ?: return
        val cseqNumber = cseq.substringBefore(" ")
        val requestUri = contact.substringBefore(";ob")
        val match = CONTACT_REGEX.find(requestUri) ?: return
        val host = match.groupValues[1]
        val port = match.groupValues[2].toIntOrNull() ?: 5060
        val ack = listOf(
            "ACK $requestUri SIP/2.0",
            "Via: SIP/2.0/UDP $advertisedAddress:${socket.localPort};" +
                "branch=z9hG4bKack${System.nanoTime()}",
            "Max-Forwards: 70",
            "From: $from",
            "To: $to",
            "Call-ID: $callId",
            "CSeq: $cseqNumber ACK",
            "Content-Length: 0",
        ).joinToString("\r\n") + "\r\n\r\n"
        val bytes = ack.toByteArray(Charsets.UTF_8)
        socket.send(
            DatagramPacket(bytes, bytes.size, InetAddress.getByName(host), port)
        )
        Log.i(TAG, "ACK to $host:$port (${packet.address})")
    }

    private fun sendResponse(packet: DatagramPacket, response: String) {
        val bytes = response.toByteArray(Charsets.UTF_8)
        Log.i(TAG, "OUT ${packet.address}:${packet.port} ${response.lineSequence().first()}")
        socket.send(
            DatagramPacket(bytes, bytes.size, packet.address, packet.port)
        )
    }

    /**
     * Отправляет INVITE на Contact, полученный в последнем REGISTER.
     * Используется тестом входящего SIP-звонка.
     */
    fun sendInvite() {
        val contact = contactUri ?: error("no registered Contact")
        val requestUri = contact.substringBefore(";ob")
        val match = CONTACT_REGEX.find(requestUri)
            ?: error("cannot parse Contact: $contact")
        val host = match.groupValues[1]
        val port = match.groupValues[2].toIntOrNull() ?: 5060
        val localPort = socket.localPort
        val branch = "z9hG4bK" + System.nanoTime()
        val fromTag = "fakecaller" + System.currentTimeMillis()
        val callId = "fakecall-" + System.nanoTime() + "@$advertisedAddress"
        val sdp = listOf(
            "v=0",
            "o=- 1 1 IN IP4 $advertisedAddress",
            "s=-",
            "c=IN IP4 $advertisedAddress",
            "t=0 0",
            "m=audio 15062 RTP/AVP 0 8 101",
            "a=rtpmap:0 PCMU/8000",
            "a=rtpmap:8 PCMA/8000",
            "a=rtpmap:101 telephone-event/8000",
            "a=fmtp:101 0-15",
            "a=sendrecv",
        ).joinToString("\r\n") + "\r\n"
        val headers = listOf(
            "INVITE $requestUri SIP/2.0",
            "Via: SIP/2.0/UDP $advertisedAddress:$localPort;branch=$branch",
            "Max-Forwards: 70",
            "From: \"Fake Caller\" <sip:2002@$advertisedAddress>;tag=$fromTag",
            "To: <sip:1001@$advertisedAddress>",
            "Call-ID: $callId",
            "CSeq: 1 INVITE",
            "Contact: <sip:2002@$advertisedAddress:$localPort>",
            "Content-Type: application/sdp",
            "Content-Length: ${sdp.toByteArray(Charsets.UTF_8).size}",
        )
        val message = headers.joinToString("\r\n") + "\r\n\r\n" + sdp
        val bytes = message.toByteArray(Charsets.UTF_8)
        socket.send(
            DatagramPacket(bytes, bytes.size, InetAddress.getByName(host), port)
        )
    }

    private fun parseHeaders(message: String): Map<String, List<String>> {
        val result = LinkedHashMap<String, MutableList<String>>()
        for (line in message.lineSequence().drop(1)) {
            if (line.isEmpty()) break
            val index = line.indexOf(':')
            if (index <= 0) continue
            val name = line.substring(0, index).trim().lowercase()
            result.getOrPut(name) { mutableListOf() }
                .add(line.substring(index + 1).trim())
        }
        return result
    }

    private fun buildResponse(
        message: String,
        status: String,
        extra: List<String>,
    ): String {
        val headers = parseHeaders(message)
        val to = headers.getValue("to").firstOrNull().orEmpty().let { value ->
            if (value.contains(";tag=", ignoreCase = true)) value
            else "$value;tag=fake"
        }
        val lines = buildList {
            add("SIP/2.0 $status")
            headers.getValue("via").forEach { add("Via: $it") }
            headers.getValue("from").firstOrNull()?.let { add("From: $it") }
            add("To: $to")
            headers.getValue("call-id").firstOrNull()?.let { add("Call-ID: $it") }
            headers.getValue("cseq").firstOrNull()?.let { add("CSeq: $it") }
            addAll(extra)
            add("Content-Length: 0")
        }
        return lines.joinToString("\r\n") + "\r\n\r\n"
    }

    private companion object {
        const val TAG = "FakeSipRegistrar"
        val CONTACT_REGEX = Regex(
            "sip:(?:[^@]+)@([^:;>]+)(?::(\\d+))?"
        )
    }
}
