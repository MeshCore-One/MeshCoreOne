package one.meshcore.transport

import java.net.InetAddress
import java.net.Socket

interface TcpConnectBinding {
    fun resolveAll(): Array<InetAddress>?

    fun bindSocket(socket: Socket)

    fun observeBoundNetworkLost(onLost: () -> Unit): AutoCloseable = AutoCloseable {}
}

fun interface TcpSocketNetworkBinder {
    fun openBinding(host: String): TcpConnectBinding?
}

sealed class TcpTransportException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    class ConnectionFailed(val reason: String, cause: Throwable? = null) :
        TcpTransportException("connection failed: $reason", cause)

    class ConnectionTimeout : TcpTransportException("connection timed out")

    class InvalidHost : TcpTransportException("invalid host")

    class InvalidPort : TcpTransportException("invalid port")
}
