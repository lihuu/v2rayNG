package com.v2ray.ang.core

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream

class DirectCoreDnsWireTest {
    private fun encodeName(name: String): ByteArray {
        val out = ByteArrayOutputStream()
        for (label in name.split('.')) {
            val bytes = label.toByteArray(Charsets.US_ASCII)
            out.write(bytes.size)
            out.write(bytes, 0, bytes.size)
        }
        out.write(0)
        return out.toByteArray()
    }

    private fun response(
        id: Int = 0x1234,
        flags: Int = 0x8180,
        qdCount: Int = 1,
        anCount: Int = 1,
        questionName: String = "proxy.example.org",
        questionType: Int = DirectCoreDnsWire.TYPE_A,
        questionClass: Int = 1,
        answers: ByteArray = answerA(0xC0, 0x0C, byteArrayOf(192.toByte(), 0, 2, 9)),
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write((id ushr 8) and 0xFF)
        out.write(id and 0xFF)
        out.write((flags ushr 8) and 0xFF)
        out.write(flags and 0xFF)
        out.write((qdCount ushr 8) and 0xFF)
        out.write(qdCount and 0xFF)
        out.write((anCount ushr 8) and 0xFF)
        out.write(anCount and 0xFF)
        repeat(4) { out.write(0) }
        if (qdCount >= 1) {
            val qname = encodeName(questionName)
            out.write(qname, 0, qname.size)
            out.write((questionType ushr 8) and 0xFF)
            out.write(questionType and 0xFF)
            out.write((questionClass ushr 8) and 0xFF)
            out.write(questionClass and 0xFF)
        }
        if (anCount >= 1) {
            out.write(answers, 0, answers.size)
        }
        return out.toByteArray()
    }

    private fun answerA(ptrHigh: Int, ptrLow: Int, address: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ptrHigh)
        out.write(ptrLow)
        out.write(0)
        out.write(DirectCoreDnsWire.TYPE_A)
        out.write(0)
        out.write(1)
        repeat(4) { out.write(0) }
        out.write(0)
        out.write(address.size)
        out.write(address, 0, address.size)
        return out.toByteArray()
    }

    private fun answerAaaa(ptrHigh: Int, ptrLow: Int, address: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ptrHigh)
        out.write(ptrLow)
        out.write(0)
        out.write(DirectCoreDnsWire.TYPE_AAAA)
        out.write(0)
        out.write(1)
        repeat(4) { out.write(0) }
        out.write(0)
        out.write(address.size)
        out.write(address, 0, address.size)
        return out.toByteArray()
    }

    private fun answerCname(ownerPtrHigh: Int, ownerPtrLow: Int, target: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(ownerPtrHigh)
        out.write(ownerPtrLow)
        out.write(0)
        out.write(5)
        out.write(0)
        out.write(1)
        repeat(4) { out.write(0) }
        val name = encodeName(target)
        out.write((name.size ushr 8) and 0xFF)
        out.write(name.size and 0xFF)
        out.write(name, 0, name.size)
        return out.toByteArray()
    }

    private fun parse(
        packet: ByteArray,
        expectedId: Int = 0x1234,
        expectedHost: String = "proxy.example.org",
        expectedType: Int = DirectCoreDnsWire.TYPE_A,
        offset: Int = 0,
        length: Int = packet.size - offset,
    ) = DirectCoreDnsWire.parseResponse(packet, offset, length, expectedId, expectedHost, expectedType)

    @Test
    fun buildsStrictAAndAaaaQueries() {
        val a = DirectCoreDnsWire.buildQuery(0x1234, "Proxy.Example.ORG", DirectCoreDnsWire.TYPE_A)
        assertTrue(a != null)
        assertEquals(0x12, a!![0].toInt() and 0xFF)
        assertEquals(0x34, a[1].toInt() and 0xFF)
        assertEquals(0x01, a[2].toInt() and 0xFF)
        assertEquals(0x00, a[3].toInt() and 0xFF)
        assertEquals(1, a[5].toInt())
        val expectedQuestion = encodeName("proxy.example.org")
        assertArrayEquals(expectedQuestion, a.copyOfRange(12, 12 + expectedQuestion.size))
        assertEquals(1, a[12 + expectedQuestion.size + 1].toInt())
        assertArrayEquals(
            byteArrayOf(0, 1, 0, 1),
            a.copyOfRange(a.size - 4, a.size),
        )
        val aaaa = DirectCoreDnsWire.buildQuery(0, "proxy.example.org", DirectCoreDnsWire.TYPE_AAAA)
        assertArrayEquals(byteArrayOf(0, 28, 0, 1), aaaa!!.copyOfRange(aaaa.size - 4, aaaa.size))
        assertNull(DirectCoreDnsWire.buildQuery(-1, "proxy.example.org", DirectCoreDnsWire.TYPE_A))
        assertNull(DirectCoreDnsWire.buildQuery(0x10000, "proxy.example.org", DirectCoreDnsWire.TYPE_A))
        assertNull(DirectCoreDnsWire.buildQuery(1, "proxy.example.org", 5))
        assertNull(DirectCoreDnsWire.buildQuery(1, "bad_host.example", DirectCoreDnsWire.TYPE_A))
        assertNull(DirectCoreDnsWire.buildQuery(1, "-bad.example", DirectCoreDnsWire.TYPE_A))
        assertNull(DirectCoreDnsWire.buildQuery(1, "bad..example", DirectCoreDnsWire.TYPE_A))
    }

    @Test
    fun parsesValidCompressedAnswerAndHonorsPacketOffset() {
        val packet = response()
        val parsed = parse(packet)
        assertTrue(parsed is DirectCoreDnsWire.Response.Answer)
        assertArrayEquals(byteArrayOf(192.toByte(), 0, 2, 9), (parsed as DirectCoreDnsWire.Response.Answer).address)

        val padded = byteArrayOf(9, 9, 9, 9) + packet
        val offsetParsed = parse(padded, offset = 4)
        assertTrue(offsetParsed is DirectCoreDnsWire.Response.Answer)
    }

    @Test
    fun skipsCnameChainAndParsesAaaaAnswer() {
        val ipv6 = byteArrayOf(
            0x20, 0x01, 0x0d, 0xb8.toByte(), 0, 0, 0, 0,
            0, 0, 0, 0, 0, 0, 0, 9,
        )
        val answers = answerCname(0xC0, 0x0C, "target.example.org") +
            answerAaaa(0xC0, 0x0C, ipv6)
        val packet = response(
            anCount = 2,
            questionType = DirectCoreDnsWire.TYPE_AAAA,
            answers = answers,
        )
        val parsed = parse(packet, expectedType = DirectCoreDnsWire.TYPE_AAAA)
        assertTrue(parsed is DirectCoreDnsWire.Response.Answer)
        assertArrayEquals(ipv6, (parsed as DirectCoreDnsWire.Response.Answer).address)
    }

    @Test
    fun rejectsMismatchedTransactionFlagsQuestionTypeAndClass() {
        val base = response()
        assertTrue(parse(base, expectedId = 0x1235) is DirectCoreDnsWire.Response.Ignored)
        assertTrue(parse(response(flags = 0x0180)) is DirectCoreDnsWire.Response.Ignored)
        assertTrue(parse(response(flags = 0x8980)) is DirectCoreDnsWire.Response.Ignored)
        assertTrue(parse(response(qdCount = 0)) is DirectCoreDnsWire.Response.Ignored)
        assertTrue(parse(response(qdCount = 2)) is DirectCoreDnsWire.Response.Ignored)
        assertTrue(parse(response(questionName = "other.example.org")) is DirectCoreDnsWire.Response.Ignored)
        assertTrue(parse(response(questionType = DirectCoreDnsWire.TYPE_AAAA)) is DirectCoreDnsWire.Response.Ignored)
        assertTrue(parse(response(questionClass = 3)) is DirectCoreDnsWire.Response.Ignored)
        assertTrue(parse(base, offset = 1) is DirectCoreDnsWire.Response.Ignored)
        assertTrue(parse(base, length = 11) is DirectCoreDnsWire.Response.Ignored)
    }

    @Test
    fun treatsTruncatedAndErrorResponsesAsNoAnswer() {
        assertTrue(parse(response(flags = 0x8380)) is DirectCoreDnsWire.Response.NoAnswer)
        val nxdomain = parse(response(flags = 0x8183, anCount = 0, answers = ByteArray(0)))
        assertTrue(nxdomain is DirectCoreDnsWire.Response.NoAnswer)
        assertEquals(3, (nxdomain as DirectCoreDnsWire.Response.NoAnswer).rcode)
        val noAnswers = parse(response(anCount = 0, answers = ByteArray(0)))
        assertTrue(noAnswers is DirectCoreDnsWire.Response.NoAnswer)
        assertEquals(0, (noAnswers as DirectCoreDnsWire.Response.NoAnswer).rcode)
    }

    @Test
    fun rejectsMalformedBoundsAndCompressionLoops() {
        val base = response()
        assertTrue(parse(base.copyOf(11)) is DirectCoreDnsWire.Response.Ignored)
        assertTrue(parse(base.copyOf(base.size - 1)) is DirectCoreDnsWire.Response.Ignored)
        val wrongRdataLength = response(
            answers = answerA(0xC0, 0x0C, byteArrayOf(192.toByte(), 0, 2)),
        )
        assertTrue(parse(wrongRdataLength) is DirectCoreDnsWire.Response.Ignored)
        val badLabelLength = base.copyOf()
        badLabelLength[12] = 64
        assertTrue(parse(badLabelLength) is DirectCoreDnsWire.Response.Ignored)
        val badPointerTarget = base.copyOf()
        badPointerTarget[12] = 0xC0.toByte()
        badPointerTarget[13] = 0xFF.toByte()
        assertTrue(parse(badPointerTarget) is DirectCoreDnsWire.Response.Ignored)

        val loop = ByteArrayOutputStream()
        loop.write(0x12)
        loop.write(0x34)
        loop.write(0x81)
        loop.write(0x80)
        loop.write(0)
        loop.write(1)
        loop.write(0)
        loop.write(1)
        repeat(4) { loop.write(0) }
        loop.write(0xC0)
        loop.write(0x0C)
        loop.write(0)
        loop.write(1)
        loop.write(0)
        loop.write(1)
        repeat(12) { loop.write(0) }
        assertTrue(parse(loop.toByteArray()) is DirectCoreDnsWire.Response.Ignored)
    }
}
