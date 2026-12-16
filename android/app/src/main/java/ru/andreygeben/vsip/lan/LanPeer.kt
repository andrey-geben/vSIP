package ru.andreygeben.vsip.lan

const val LAN_SERVICE_TYPE = "_vsip._tcp."

data class LanPeer(
    val serviceName: String,
    val name: String,
    val deviceId: String,
    val host: String,
    val port: Int,
)
