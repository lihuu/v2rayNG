package com.v2ray.ang.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.TimeUnit

internal enum class DirectCoreResolveFailure {
    NO_NETWORK,
    NO_DNS_SERVER,
    TIMEOUT,
    CANCELLED,
    NETWORK_CHANGED,
    FAILED,
}

internal sealed interface DirectCoreResolveResult {
    data class Success(val address: String) : DirectCoreResolveResult
    data class Failure(val reason: DirectCoreResolveFailure) : DirectCoreResolveResult
}

/**
 * Resolves one node endpoint domain before the IP-only direct-core kernel starts.
 *
 * Implementations must use the authorized bootstrap network, must not fall back to another
 * resolver, and must observe both the deadline and cancellation.
 */
internal interface DirectCoreEndpointResolver {
    fun resolve(
        host: String,
        timeoutMillis: Long,
        isCancelled: () -> Boolean,
    ): DirectCoreResolveResult
}

/**
 * Bootstrap resolver for the app adapter layer. It queries the DNS servers of the active,
 * non-VPN network that has the INTERNET capability, pins each UDP socket to that network and
 * validates the DNS response before returning one literal address. The kernel still receives
 * only literal IP endpoints; no resolved address is persisted or reused after a reload.
 */
internal class AndroidDirectCoreEndpointResolver(
    context: Context,
) : DirectCoreEndpointResolver {
    private val appContext = context.applicationContext ?: context

    override fun resolve(
        host: String,
        timeoutMillis: Long,
        isCancelled: () -> Boolean,
    ): DirectCoreResolveResult {
        if (timeoutMillis <= 0L) return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.TIMEOUT)
        if (isCancelled()) return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.CANCELLED)
        val connectivity = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.NO_NETWORK)
        val network = connectivity.activeNetwork
            ?: return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.NO_NETWORK)
        if (!isAuthorizedBootstrapNetwork(connectivity, network)) {
            return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.NO_NETWORK)
        }
        val linkProperties = try {
            connectivity.getLinkProperties(network)
        } catch (_: RuntimeException) {
            null
        } ?: return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.NO_NETWORK)
        val dnsServers = linkProperties.dnsServers.filter { server ->
            !server.isAnyLocalAddress && !server.isMulticastAddress
        }
        if (dnsServers.isEmpty()) {
            return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.NO_DNS_SERVER)
        }

        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
        var anyTimeout = false
        var anyDefinitive = false
        for (type in intArrayOf(DirectCoreDnsWire.TYPE_A, DirectCoreDnsWire.TYPE_AAAA)) {
            for (server in dnsServers) {
                if (isCancelled()) return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.CANCELLED)
                if (!isCurrentBootstrapNetwork(connectivity, network)) {
                    return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.NETWORK_CHANGED)
                }
                val now = System.nanoTime()
                if (now >= deadline) {
                    return DirectCoreResolveResult.Failure(
                        if (anyDefinitive) DirectCoreResolveFailure.FAILED else DirectCoreResolveFailure.TIMEOUT
                    )
                }
                val attemptDeadline = minOf(deadline, now + ATTEMPT_TIMEOUT_NANOS)
                when (val outcome = queryOnce(network, server, host, type, attemptDeadline, connectivity, isCancelled)) {
                    is QueryOutcome.Address -> {
                        if (isCancelled()) {
                            return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.CANCELLED)
                        }
                        if (!isCurrentBootstrapNetwork(connectivity, network)) {
                            return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.NETWORK_CHANGED)
                        }
                        val literal = try {
                            InetAddress.getByAddress(outcome.bytes).hostAddress
                        } catch (_: Exception) {
                            null
                        } ?: return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.FAILED)
                        return DirectCoreResolveResult.Success(literal)
                    }

                    QueryOutcome.NoAnswer -> anyDefinitive = true
                    QueryOutcome.Timeout -> anyTimeout = true
                    QueryOutcome.Cancelled -> {
                        return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.CANCELLED)
                    }

                    QueryOutcome.NetworkChanged -> {
                        return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.NETWORK_CHANGED)
                    }

                    QueryOutcome.Failed -> Unit
                }
            }
        }
        if (isCancelled()) return DirectCoreResolveResult.Failure(DirectCoreResolveFailure.CANCELLED)
        return DirectCoreResolveResult.Failure(
            if (anyTimeout && !anyDefinitive) DirectCoreResolveFailure.TIMEOUT else DirectCoreResolveFailure.FAILED
        )
    }

    private fun queryOnce(
        network: Network,
        server: InetAddress,
        host: String,
        type: Int,
        deadlineNanos: Long,
        connectivity: ConnectivityManager,
        isCancelled: () -> Boolean,
    ): QueryOutcome {
        val queryId = ThreadLocalRandom.current().nextInt(0x10000)
        val query = DirectCoreDnsWire.buildQuery(queryId, host, type) ?: return QueryOutcome.Failed
        val socket = try {
            DatagramSocket(null)
        } catch (_: Exception) {
            return QueryOutcome.Failed
        }
        try {
            try {
                network.bindSocket(socket)
                socket.connect(server, DNS_PORT)
                socket.send(DatagramPacket(query, query.size, server, DNS_PORT))
            } catch (_: Exception) {
                return if (isCancelled()) QueryOutcome.Cancelled else QueryOutcome.Failed
            }
            val buffer = ByteArray(MAX_DNS_PACKET_BYTES)
            while (true) {
                if (isCancelled()) return QueryOutcome.Cancelled
                if (!isCurrentBootstrapNetwork(connectivity, network)) return QueryOutcome.NetworkChanged
                val remaining = deadlineNanos - System.nanoTime()
                if (remaining <= 0L) return QueryOutcome.Timeout
                val waitMillis = TimeUnit.NANOSECONDS.toMillis(remaining).coerceIn(1L, RECEIVE_POLL_MILLIS)
                socket.soTimeout = waitMillis.toInt()
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    socket.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    return if (isCancelled()) QueryOutcome.Cancelled else QueryOutcome.Failed
                }
                when (val response = DirectCoreDnsWire.parseResponse(
                        packet.data,
                        packet.offset,
                        packet.length,
                        queryId,
                        host,
                        type,
                    )
                ) {
                    is DirectCoreDnsWire.Response.Answer -> return QueryOutcome.Address(response.address)
                    is DirectCoreDnsWire.Response.NoAnswer -> return QueryOutcome.NoAnswer
                    DirectCoreDnsWire.Response.Ignored -> Unit
                }
            }
        } finally {
            socket.close()
        }
    }

    private fun isAuthorizedBootstrapNetwork(
        connectivity: ConnectivityManager,
        network: Network,
    ): Boolean {
        val capabilities = try {
            connectivity.getNetworkCapabilities(network)
        } catch (_: RuntimeException) {
            null
        } ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }

    private fun isCurrentBootstrapNetwork(
        connectivity: ConnectivityManager,
        network: Network,
    ): Boolean = connectivity.activeNetwork == network && isAuthorizedBootstrapNetwork(connectivity, network)

    private sealed interface QueryOutcome {
        data class Address(val bytes: ByteArray) : QueryOutcome
        data object NoAnswer : QueryOutcome
        data object Timeout : QueryOutcome
        data object Cancelled : QueryOutcome
        data object NetworkChanged : QueryOutcome
        data object Failed : QueryOutcome
    }

    private companion object {
        const val DNS_PORT = 53
        const val MAX_DNS_PACKET_BYTES = 1232
        const val RECEIVE_POLL_MILLIS = 200L
        const val ATTEMPT_TIMEOUT_NANOS = 1_200_000_000L
    }
}

/**
 * Strict DNS wire format helper for the bootstrap resolver. It validates transaction ID,
 * response flags, question name/type/class and answer bounds so a mismatched or malformed
 * packet cannot supply an endpoint address.
 */
internal object DirectCoreDnsWire {
    const val TYPE_A = 1
    const val TYPE_AAAA = 28
    private const val CLASS_IN = 1
    private const val MAX_NAME_JUMPS = 32

    sealed interface Response {
        data class Answer(val address: ByteArray) : Response
        data class NoAnswer(val rcode: Int) : Response
        data object Ignored : Response
    }

    fun buildQuery(id: Int, host: String, type: Int): ByteArray? {
        if (id !in 0..0xFFFF) return null
        if (type != TYPE_A && type != TYPE_AAAA) return null
        val normalized = normalizeHost(host) ?: return null
        val out = ByteArrayOutputStream()
        out.write((id ushr 8) and 0xFF)
        out.write(id and 0xFF)
        out.write(0x01)
        out.write(0x00)
        out.write(0)
        out.write(1)
        repeat(6) { out.write(0) }
        for (label in normalized.split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            if (bytes.isEmpty() || bytes.size > 63) return null
            out.write(bytes.size)
            out.write(bytes, 0, bytes.size)
        }
        out.write(0)
        out.write((type ushr 8) and 0xFF)
        out.write(type and 0xFF)
        out.write(0)
        out.write(CLASS_IN)
        return out.toByteArray()
    }

    fun parseResponse(
        packet: ByteArray,
        offset: Int,
        length: Int,
        expectedId: Int,
        expectedHost: String,
        expectedType: Int,
    ): Response {
        val start = offset
        val end = offset + length
        if (start < 0 || length < 12 || end > packet.size) return Response.Ignored
        val id = u16(packet, start)
        if (id != expectedId) return Response.Ignored
        val flags = u16(packet, start + 2)
        if ((flags and 0x8000) == 0) return Response.Ignored
        if (((flags ushr 11) and 0xF) != 0) return Response.Ignored
        val questionCount = u16(packet, start + 4)
        val answerCount = u16(packet, start + 6)
        if (questionCount != 1) return Response.Ignored
        val expectedHostName = normalizeHost(expectedHost) ?: return Response.Ignored
        val question = readName(packet, start + 12, start, end) ?: return Response.Ignored
        if (!question.first.equals(expectedHostName, ignoreCase = true)) return Response.Ignored
        val questionEnd = question.second
        if (questionEnd + 4 > end) return Response.Ignored
        if (u16(packet, questionEnd) != expectedType || u16(packet, questionEnd + 2) != CLASS_IN) {
            return Response.Ignored
        }
        val rcode = flags and 0xF
        if ((flags and 0x0200) != 0) return Response.NoAnswer(rcode)
        if (rcode != 0) return Response.NoAnswer(rcode)

        var cursor = questionEnd + 4
        for (index in 0 until answerCount) {
            val owner = readName(packet, cursor, start, end) ?: return Response.Ignored
            cursor = owner.second
            if (cursor + 10 > end) return Response.Ignored
            val type = u16(packet, cursor)
            val clazz = u16(packet, cursor + 2)
            val dataLength = u16(packet, cursor + 8)
            cursor += 10
            if (cursor + dataLength > end) return Response.Ignored
            if (type == expectedType && clazz == CLASS_IN) {
                val expectedLength = if (expectedType == TYPE_A) 4 else 16
                if (dataLength != expectedLength) return Response.Ignored
                return Response.Answer(packet.copyOfRange(cursor, cursor + dataLength))
            }
            cursor += dataLength
        }
        return Response.NoAnswer(rcode)
    }

    private fun normalizeHost(host: String): String? {
        val value = host.trim().lowercase(Locale.ROOT)
        if (value.isEmpty() || value.length > 253 || value.endsWith('.')) return null
        if (value.startsWith('.') || value.contains("..")) return null
        val labels = value.split('.')
        if (labels.any { label ->
                label.isEmpty() || label.length > 63 ||
                    label.startsWith('-') || label.endsWith('-') ||
                    label.any { c -> !(c in 'a'..'z' || c in '0'..'9' || c == '-') }
            }
        ) return null
        return value
    }

    private fun readName(
        packet: ByteArray,
        nameStart: Int,
        messageStart: Int,
        end: Int,
    ): Pair<String, Int>? {
        val labels = ArrayList<String>()
        var cursor = nameStart
        var returnOffset = -1
        var jumps = 0
        while (true) {
            if (cursor < messageStart || cursor >= end) return null
            val length = packet[cursor].toInt() and 0xFF
            if (length == 0) {
                if (returnOffset < 0) returnOffset = cursor + 1
                return labels.joinToString(".") to returnOffset
            }
            when (length and 0xC0) {
                0xC0 -> {
                    if (cursor + 1 >= end) return null
                    val pointer = ((length and 0x3F) shl 8) or (packet[cursor + 1].toInt() and 0xFF)
                    if (returnOffset < 0) returnOffset = cursor + 2
                    if (pointer < messageStart || pointer >= end) return null
                    if (++jumps > MAX_NAME_JUMPS) return null
                    cursor = pointer
                }

                0x00 -> {
                    if (length > 63 || cursor + 1 + length > end) return null
                    if (labels.size >= 128) return null
                    val bytes = packet.copyOfRange(cursor + 1, cursor + 1 + length)
                    if (bytes.any { byte ->
                            val c = byte.toInt() and 0xFF
                            c < 0x21 || c > 0x7E
                        }
                    ) return null
                    labels.add(String(bytes, Charsets.US_ASCII).lowercase(Locale.ROOT))
                    cursor += 1 + length
                }

                else -> return null
            }
        }
    }

    private fun u16(packet: ByteArray, index: Int): Int {
        val high = packet[index].toInt() and 0xFF
        val low = packet[index + 1].toInt() and 0xFF
        return (high shl 8) or low
    }
}
