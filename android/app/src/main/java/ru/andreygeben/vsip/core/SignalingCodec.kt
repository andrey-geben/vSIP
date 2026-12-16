package ru.andreygeben.vsip.core

import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Формат ручного обмена WebRTC-сигнализацией без сервера.
 *
 * Код offer/answer — текст, который можно скопировать, отправить через
 * SMS/мессенджер или показать QR-кодом. SDP сжат deflate, чтобы код
 * занимал меньше места. Вся полезная нагрузка подписывается ключом
 * устройства; сервер/посредник не может незаметно подменить SDP.
 */
object SignalingCodec {
    const val PROTOCOL_VERSION = "VSIP1"

    data class InviteOffer(
        val code: String,
        val displayName: String,
        val deviceId: String,
        val publicKeyEncoded: ByteArray,
        val nonce: ByteArray,
        val issuedAt: Long,
        val sdp: String,
    )

    data class InviteAnswer(
        val code: String,
        val displayName: String,
        val deviceId: String,
        val publicKeyEncoded: ByteArray,
        val nonce: ByteArray,
        val issuedAt: Long,
        val offerHash: ByteArray,
        val sdp: String,
    )

    fun createOffer(
        identity: DeviceIdentity,
        sdp: String,
        issuedAt: Long = System.currentTimeMillis(),
        nonce: ByteArray = CryptoUtil.randomBytes(16),
    ): String {
        val header = "$PROTOCOL_VERSION-OFFER"
        val body = buildBody(
            header,
            listOf(
                "key" to CryptoUtil.base64Url(identity.publicKeyEncoded),
                "name" to CryptoUtil.base64Url(
                    identity.displayName.toByteArray(Charsets.UTF_8)
                ),
                "nonce" to CryptoUtil.base64Url(nonce),
                "time" to issuedAt.toString(),
                "sdp" to deflate(sdp),
            ),
        )
        return signBody(body, identity)
    }

    fun createAnswer(
        identity: DeviceIdentity,
        offerCode: String,
        sdp: String,
        issuedAt: Long = System.currentTimeMillis(),
        nonce: ByteArray = CryptoUtil.randomBytes(16),
    ): String {
        val header = "$PROTOCOL_VERSION-ANSWER"
        val body = buildBody(
            header,
            listOf(
                "key" to CryptoUtil.base64Url(identity.publicKeyEncoded),
                "name" to CryptoUtil.base64Url(
                    identity.displayName.toByteArray(Charsets.UTF_8)
                ),
                "nonce" to CryptoUtil.base64Url(nonce),
                "time" to issuedAt.toString(),
                "offer" to CryptoUtil.base64Url(offerHash(offerCode)),
                "sdp" to deflate(sdp),
            ),
        )
        return signBody(body, identity)
    }

    fun offerHash(offerCode: String): ByteArray =
        CryptoUtil.sha256(
            canonicalCode(offerCode).toByteArray(Charsets.UTF_8)
        )

    /**
     * Достаёт из текста сообщения только подписанный код vSIP.
     *
     * Пользователь может вставить всё сообщение из мессенджера: перед
     * заголовком кода могут быть пояснения, а после строки sig= — ссылка
     * на скачивание APK и подсказки. Для проверки подписи и привязки
     * answer к offer нужен именно канонический код без этих дополнений.
     *
     * Возвращает null, если в тексте нет заголовка и строки подписи.
     */
    fun extractCode(text: String): String? {
        val lines = text
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .trim()
            .lines()
        val start = lines.indexOfFirst {
            it == "$PROTOCOL_VERSION-OFFER" ||
                it == "$PROTOCOL_VERSION-ANSWER"
        }
        if (start < 0) return null
        val signatureLine = (start + 1 until lines.size).firstOrNull {
            lines[it].startsWith("sig=")
        } ?: return null
        return lines.subList(start, signatureLine + 1).joinToString("\n")
    }

    private fun canonicalCode(code: String): String =
        extractCode(code) ?: code.trim()

    fun parseOffer(code: String): InviteOffer {
        val canonical = canonicalCode(code)
        val (header, body, fields) = parseSignedBody(canonical)
        require(header == "$PROTOCOL_VERSION-OFFER") {
            "Это не offer-код vSIP"
        }
        val key = CryptoUtil.base64UrlDecode(fields.require("key"))
        return InviteOffer(
            code = canonical,
            displayName = decodeName(fields.require("name")),
            deviceId = CryptoUtil.deviceId(key),
            publicKeyEncoded = key,
            nonce = CryptoUtil.base64UrlDecode(fields.require("nonce")),
            issuedAt = fields.require("time").toLongOrNull()
                ?: error("Некорректное время"),
            sdp = inflate(fields.require("sdp")),
        )
    }

    fun parseAnswer(
        code: String,
        expectedOfferHash: ByteArray? = null,
    ): InviteAnswer {
        val canonical = canonicalCode(code)
        val (header, _, fields) = parseSignedBody(canonical)
        require(header == "$PROTOCOL_VERSION-ANSWER") {
            "Это не answer-код vSIP"
        }
        val key = CryptoUtil.base64UrlDecode(fields.require("key"))
        val answerOfferHash = CryptoUtil.base64UrlDecode(
            fields.require("offer")
        )
        if (expectedOfferHash != null) {
            require(answerOfferHash.contentEquals(expectedOfferHash)) {
                "Answer относится к другому offer"
            }
        }
        return InviteAnswer(
            code = canonical,
            displayName = decodeName(fields.require("name")),
            deviceId = CryptoUtil.deviceId(key),
            publicKeyEncoded = key,
            nonce = CryptoUtil.base64UrlDecode(fields.require("nonce")),
            issuedAt = fields.require("time").toLongOrNull()
                ?: error("Некорректное время"),
            offerHash = answerOfferHash,
            sdp = inflate(fields.require("sdp")),
        )
    }

    fun safetyCode(
        offerPublicKey: ByteArray,
        answerPublicKey: ByteArray,
    ): String = CryptoUtil.safetyCode(offerPublicKey, answerPublicKey)

    // ------------------------------------------------------------------

    private fun buildBody(
        header: String,
        fields: List<Pair<String, String>>,
    ): String = buildString {
        appendLine(header)
        fields.forEach { (name, value) -> appendLine("$name=$value") }
    }

    private fun signBody(body: String, identity: DeviceIdentity): String {
        val signature = identity.sign(body.toByteArray(Charsets.UTF_8))
        return body + "sig=" + CryptoUtil.base64Url(signature)
    }

    private fun parseSignedBody(
        code: String,
    ): Triple<String, String, Map<String, String>> {
        val text = code.trim()
        val sigMarker = "\nsig="
        val sigIndex = text.lastIndexOf(sigMarker)
        require(sigIndex > 0) { "Некорректный формат кода" }

        val body = text.substring(0, sigIndex + 1)
        val signatureText = text.substring(sigIndex + sigMarker.length)
        val signature = CryptoUtil.base64UrlDecode(signatureText)

        val lines = body.removeSuffix("\n").split('\n')
        val header = lines.first()
        val fields = LinkedHashMap<String, String>()
        for (line in lines.drop(1)) {
            val eq = line.indexOf('=')
            require(eq > 0) { "Некорректное поле кода" }
            fields[line.substring(0, eq)] = line.substring(eq + 1)
        }

        val publicKey = CryptoUtil.base64UrlDecode(fields.require("key"))
        require(
            CryptoUtil.verify(
                publicKey,
                body.toByteArray(Charsets.UTF_8),
                signature,
            )
        ) { "Подпись кода неверна" }

        return Triple(header, body, fields)
    }

    private fun Map<String, String>.require(name: String): String =
        this[name] ?: error("В коде отсутствует поле $name")

    private fun decodeName(encoded: String): String =
        CryptoUtil.base64UrlDecode(encoded)
            .toString(Charsets.UTF_8)
            .take(128)

    private fun deflate(value: String): String {
        val deflater = Deflater(Deflater.BEST_COMPRESSION, true)
        try {
            deflater.setInput(value.toByteArray(Charsets.UTF_8))
            deflater.finish()
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            while (!deflater.finished()) {
                val count = deflater.deflate(buffer)
                if (count == 0) break
                output.write(buffer, 0, count)
            }
            return CryptoUtil.base64Url(output.toByteArray())
        } finally {
            deflater.end()
        }
    }

    private fun inflate(value: String): String {
        val inflater = Inflater(true)
        try {
            inflater.setInput(CryptoUtil.base64UrlDecode(value))
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(1024)
            while (!inflater.finished()) {
                val count = inflater.inflate(buffer)
                if (count == 0) {
                    if (inflater.needsInput() || inflater.needsDictionary()) {
                        break
                    }
                } else {
                    output.write(buffer, 0, count)
                }
            }
            return output.toString("UTF-8")
        } finally {
            inflater.end()
        }
    }
}
