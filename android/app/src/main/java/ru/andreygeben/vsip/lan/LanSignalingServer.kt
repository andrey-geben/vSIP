package ru.andreygeben.vsip.lan

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import ru.andreygeben.vsip.core.DeviceIdentity
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LAN-сервер приглашающего: отдаёт подписанный offer по TCP и принимает
 * answer. Обнаружение — через NSD/mDNS.
 */
class LanSignalingServer(
    context: Context,
    private val identity: DeviceIdentity,
    private val onAnswer: (String) -> Unit,
    private val onError: (String) -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val nsdManager =
        appContext.getSystemService(Context.NSD_SERVICE) as NsdManager

    private val running = AtomicBoolean(false)
    private val answerReceived = AtomicBoolean(false)

    @Volatile
    private var offerCode: String = ""

    private var serverSocket: ServerSocket? = null
    private var serverThread: Thread? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    val port: Int
        get() = serverSocket?.localPort ?: -1

    fun start(offerCode: String) {
        if (!running.compareAndSet(false, true)) return
        this.offerCode = offerCode
        answerReceived.set(false)
        try {
            val socket = ServerSocket(0)
            serverSocket = socket
            acquireMulticastLock()
            registerService(socket.localPort)
            serverThread = Thread(
                { acceptLoop(socket) },
                "vsip-lan-server",
            ).apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            running.set(false)
            try {
                serverSocket?.close()
            } catch (_: Exception) {
            }
            serverSocket = null
            unregisterService()
            releaseMulticastLock()
            Log.w(TAG, "start", e)
            throw e
        }
    }

    fun stop() {
        if (!running.getAndSet(false)) return
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        serverThread?.interrupt()
        serverThread = null
        unregisterService()
        releaseMulticastLock()
        answerReceived.set(false)
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (running.get()) {
            try {
                socket.accept().use { client ->
                    handleClient(client)
                }
            } catch (e: SocketException) {
                if (running.get()) {
                    Log.w(TAG, "accept", e)
                }
                break
            } catch (e: Exception) {
                Log.w(TAG, "accept", e)
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.soTimeout = 10_000
            val input = DataInputStream(socket.getInputStream().buffered())
            val output = DataOutputStream(socket.getOutputStream().buffered())
            when (val command = input.readUTF()) {
                "OFFER" -> {
                    val code = if (answerReceived.get()) "" else offerCode
                    output.writeUTF(code)
                    output.flush()
                }
                "ANSWER" -> {
                    val answer = input.readUTF()
                    if (answer.isBlank()) {
                        output.writeUTF("ERROR")
                        output.flush()
                        return
                    }
                    if (answerReceived.compareAndSet(false, true)) {
                        output.writeUTF("OK")
                        output.flush()
                        try {
                            onAnswer(answer)
                        } catch (e: Exception) {
                            Log.w(TAG, "onAnswer", e)
                        }
                    } else {
                        output.writeUTF("BUSY")
                        output.flush()
                    }
                }
                else -> {
                    Log.w(TAG, "unknown LAN command: $command")
                    output.writeUTF("ERROR")
                    output.flush()
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "client", e)
        }
    }

    private fun registerService(tcpPort: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = "vSIP-${identity.deviceId.take(24)}"
            serviceType = LAN_SERVICE_TYPE
            setPort(tcpPort)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                try {
                    setAttribute("id", identity.deviceId)
                    setAttribute("name", identity.displayName.take(64))
                } catch (e: Exception) {
                    Log.w(TAG, "attributes", e)
                }
            }
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(serviceInfo: NsdServiceInfo) {
                Log.i(TAG, "NSD registered: ${serviceInfo.serviceName}")
            }

            override fun onRegistrationFailed(
                serviceInfo: NsdServiceInfo,
                errorCode: Int,
            ) {
                Log.w(TAG, "NSD registration failed: $errorCode")
                onError("mDNS-регистрация не удалась (код $errorCode)")
            }

            override fun onServiceUnregistered(serviceInfo: NsdServiceInfo) = Unit

            override fun onUnregistrationFailed(
                serviceInfo: NsdServiceInfo,
                errorCode: Int,
            ) {
                Log.w(TAG, "NSD unregistration failed: $errorCode")
            }
        }
        registrationListener = listener
        nsdManager.registerService(
            info,
            NsdManager.PROTOCOL_DNS_SD,
            listener,
        )
    }

    private fun unregisterService() {
        val listener = registrationListener ?: return
        registrationListener = null
        try {
            nsdManager.unregisterService(listener)
        } catch (e: Exception) {
            Log.w(TAG, "unregister", e)
        }
    }

    private fun acquireMulticastLock() {
        try {
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE)
                as? WifiManager ?: return
            multicastLock = wifi.createMulticastLock("vsip-lan-server").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "multicast lock", e)
            onError("не удалось включить multicast для LAN")
        }
    }

    private fun releaseMulticastLock() {
        try {
            multicastLock?.release()
        } catch (_: Exception) {
        }
        multicastLock = null
    }

    private companion object {
        const val TAG = "LanSignalingServer"
    }
}
