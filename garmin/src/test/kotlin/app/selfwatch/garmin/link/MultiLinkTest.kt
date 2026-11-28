/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.selfwatch.garmin.link

import app.selfwatch.garmin.gfdi.ByteWriter
import app.selfwatch.garmin.gfdi.Bytes
import app.selfwatch.model.fake.FakeBytePipe
import app.selfwatch.model.result.Outcome
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiLinkTest {
    private fun resp(type: Int, cid: Long = 2) = ByteWriter().u8(0).u8(type).i64(cid)

    /**
     * A pipe whose every write takes [writeMs] (a busy Bluetooth link); answers close-all and register like a watch.
     * With [autoAck] the watch acknowledges each reliable-layer data packet as it arrives, as a real watch does.
     */
    private class SlowPipe(private val writeMs: Long, private val reliable: Int, private val autoAck: Boolean = false) : app.selfwatch.model.ble.BytePipe {
        val inbox = kotlinx.coroutines.channels.Channel<ByteArray>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        val written = java.util.Collections.synchronizedList(ArrayList<ByteArray>())
        override val maxWrite: Int = 244
        override val incoming = inbox.receiveAsFlow()
        override suspend fun write(bytes: ByteArray): Outcome<Unit> {
            kotlinx.coroutines.delay(writeMs)
            written += bytes.copyOf()
            if (bytes[0].toInt() == 0 && bytes[1].toInt() == MlControl.CLOSE_ALL_REQ) {
                inbox.trySend(ByteWriter().u8(0).u8(6).i64(2).u16(0).toByteArray())
            }
            if (bytes[0].toInt() == 0 && bytes[1].toInt() == MlControl.REGISTER_REQ) {
                inbox.trySend(ByteWriter().u8(0).u8(1).i64(2).u16(1).u8(0).u8(5).u8(reliable).toByteArray())
            }
            if (autoAck && bytes[0].toInt() and 0x80 != 0 && bytes.size > 2) {
                inbox.trySend(mlr(req = ((bytes[1].toInt() and 0x3F) + 1) % 64, seq = 0, data = byteArrayOf()))
            }
            return Outcome.Ok(Unit)
        }
        override suspend fun close() { inbox.close() }
    }

    private companion object {
        /** A packet from the watch on handle 5 with the reliable header. */
        fun mlr(req: Int, seq: Int, data: ByteArray): ByteArray {
            val h = 5 and 0x07
            return byteArrayOf((0x80 or (h shl 4) or ((req shr 2) and 0x0F)).toByte(), (((req and 3) shl 6) or seq).toByte()) + data
        }

        fun dataSeqs(pipe: SlowPipe) = pipe.written.filter { it[0].toInt() and 0x80 != 0 && it.size > 2 }.map { it[1].toInt() and 0x3F }
    }

    @Test
    fun readerKeepsReadingWhileWritesAreSlow() = runTest {
        // Field capture 2026-11-27: the reader waited on Bluetooth writes, stopped reading the watch's acks,
        // and the reliable layer resent packets the watch already had. Now writes are queued.
        val pipe = SlowPipe(writeMs = 100, reliable = 1, autoAck = true)
        val link = MultiLink(pipe, backgroundScope)
        assertTrue(link.start() is Outcome.Ok)
        val ch = (link.openService(MlService.GFDI, reliable = true) as Outcome.Ok).value
        assertTrue(ch.reliable)
        val got = java.util.Collections.synchronizedList(ArrayList<ByteArray>())
        backgroundScope.launch { ch.incoming.collect { got += it } }
        val t0 = testScheduler.currentTime
        repeat(10) { ch.send(ByteArray(30) { i -> i.toByte() }) } // ~1 s of writes queued
        // The watch sends data while those writes are still going out.
        kotlinx.coroutines.delay(150)
        pipe.inbox.trySend(mlr(req = 1, seq = 0, data = byteArrayOf(7, 7, 7)))
        kotlinx.coroutines.delay(20)
        assertEquals("data read while writes are pending", 1, got.size)
        assertTrue(testScheduler.currentTime - t0 < 300)
        // The retransmit timer counts from each write, so ~1 s in the queue causes no resends.
        kotlinx.coroutines.delay(5_000)
        assertEquals("each data packet written once", (0 until 10).toList(), dataSeqs(pipe))
        link.close()
    }

    @Test
    fun packetsAcknowledgedWhileQueuedAreNotWritten() = runTest {
        // Retransmissions or data the watch has acknowledged while they waited in the queue must not go out
        // (the field capture showed the phone resending packets the watch had already acknowledged).
        val pipe = SlowPipe(writeMs = 100, reliable = 1)
        val link = MultiLink(pipe, backgroundScope)
        assertTrue(link.start() is Outcome.Ok)
        val ch = (link.openService(MlService.GFDI, reliable = true) as Outcome.Ok).value
        repeat(10) { ch.send(ByteArray(30) { i -> i.toByte() }) }
        kotlinx.coroutines.delay(150)
        pipe.inbox.trySend(mlr(req = 10, seq = 0, data = byteArrayOf()))
        kotlinx.coroutines.delay(5_000)
        val seqs = dataSeqs(pipe)
        assertTrue("acknowledged packets skipped: $seqs", seqs.size < 10)
        assertEquals("nothing written twice", seqs.distinct(), seqs)
        link.close()
    }

    @Test
    fun aFailedWriteDoesNotCloseTheLink() = runTest {
        val pipe = FakeBytePipe(20)
        pipe.onWrite = { p, b ->
            if (b[0].toInt() == 0 && b[1].toInt() == MlControl.CLOSE_ALL_REQ) p.queueIncoming(resp(6).u16(0).toByteArray())
            if (b[0].toInt() == 0 && b[1].toInt() == MlControl.REGISTER_REQ) p.queueIncoming(resp(1).u16(1).u8(0).u8(5).u8(0).toByteArray())
        }
        val link = MultiLink(pipe, backgroundScope)
        assertTrue(link.start() is Outcome.Ok)
        val ch = (link.openService(MlService.GFDI, reliable = false) as Outcome.Ok).value
        pipe.writeError = app.selfwatch.model.result.SwError.Io("busy")
        ch.send(byteArrayOf(1))
        runCurrent()
        pipe.writeError = null
        pipe.clearWrites()
        ch.send(byteArrayOf(2))
        runCurrent()
        assertFalse("pipe still open", pipe.closed)
        assertEquals(listOf(5, 2), pipe.writes().single().map { it.toInt() })
        link.close()
    }

    @Test
    fun requestLayout() {
        assertEquals("0000" + "0200000000000000" + "0100" + "02", Bytes.hex(MlControl.request(MlControl.REGISTER_REQ, 2, 1, 2)))
        assertEquals("0002" + "0200000000000000" + "0600" + "05", Bytes.hex(MlControl.request(MlControl.CLOSE_HANDLE_REQ, 2, 6, 5)))
    }

    @Test
    fun parsesResponses() {
        assertEquals(MlResponse.Registered(1, 0, 3, 1), MlResponse.parse(resp(1).u16(1).u8(0).u8(3).u8(1).toByteArray(), 2))
        // Older watches omit the reliable byte.
        assertEquals(MlResponse.Registered(1, 0, 3, 0), MlResponse.parse(resp(1).u16(1).u8(0).u8(3).toByteArray(), 2))
        assertEquals(MlResponse.Closed(6, 4, 0), MlResponse.parse(resp(3).u16(6).u8(4).u8(0).toByteArray(), 2))
        assertEquals(MlResponse.ClosedAll, MlResponse.parse(resp(6).u16(0).toByteArray(), 2))
        assertNull("other client", MlResponse.parse(resp(1, cid = 9).u16(1).u8(0).u8(3).toByteArray(), 2))
        assertNull("truncated", MlResponse.parse(byteArrayOf(0, 1, 2), 2))
    }

    @Test
    fun registersAndCarriesPlainData() = runTest {
        val pipe = FakeBytePipe(20)
        pipe.onWrite = { p, b ->
            if (b[0].toInt() == 0 && b[1].toInt() == MlControl.CLOSE_ALL_REQ) p.queueIncoming(resp(6).u16(0).toByteArray())
            if (b[0].toInt() == 0 && b[1].toInt() == MlControl.REGISTER_REQ) p.queueIncoming(resp(1).u16(1).u8(0).u8(5).u8(0).toByteArray())
        }
        val link = MultiLink(pipe, backgroundScope)
        assertTrue(link.start() is Outcome.Ok)
        val ch = (link.openService(MlService.GFDI, reliable = true) as Outcome.Ok).value
        assertFalse(ch.reliable)
        pipe.clearWrites()
        ch.send(ByteArray(45) { 1 })
        runCurrent() // writes go out on the link's writer
        // 19 data bytes per write after the handle byte.
        assertEquals(listOf(20, 20, 8), pipe.writes().map { it.size })
        assertTrue(pipe.writes().all { it[0].toInt() == 5 })
        pipe.queueIncoming(byteArrayOf(5, 9, 8, 7))
        assertEquals("090807", Bytes.hex(ch.incoming.first()))
        link.close()
    }

    @Test
    fun refusedRegistrationFails() = runTest {
        val pipe = FakeBytePipe(20)
        pipe.onWrite = { p, b ->
            if (b[1].toInt() == MlControl.CLOSE_ALL_REQ) p.queueIncoming(resp(6).toByteArray())
            if (b[1].toInt() == MlControl.REGISTER_REQ) p.queueIncoming(resp(1).u16(1).u8(1).toByteArray())
        }
        val link = MultiLink(pipe, backgroundScope)
        link.start()
        assertTrue(link.openService(MlService.GFDI, true) is Outcome.Fail)
        link.close()
    }

    @Test
    fun silentWatchTimesOut() = runTest {
        val pipe = FakeBytePipe(20)
        val link = MultiLink(pipe, backgroundScope, controlTimeoutMs = 1_000)
        assertTrue(link.start() is Outcome.Ok) // proceeds without a close-all answer
        val r = link.openService(MlService.GFDI, true)
        assertTrue(r is Outcome.Fail)
        // close-all, then two register attempts.
        assertEquals(3, pipe.writes().size)
        link.close()
    }

    @Test
    fun reRegistersGfdiWhenTheWatchClosesIt() = runTest {
        val pipe = FakeBytePipe(20)
        var registers = 0
        pipe.onWrite = { p, b ->
            if (b[1].toInt() == MlControl.CLOSE_ALL_REQ) p.queueIncoming(resp(6).toByteArray())
            if (b[1].toInt() == MlControl.REGISTER_REQ) {
                registers++
                p.queueIncoming(resp(1).u16(1).u8(0).u8(4 + registers).u8(0).toByteArray())
            }
        }
        val link = MultiLink(pipe, backgroundScope)
        link.start()
        val ch = (link.openService(MlService.GFDI, false) as Outcome.Ok).value
        pipe.queueIncoming(resp(3).u16(1).u8(5).u8(0).toByteArray())
        kotlinx.coroutines.delay(1_000)
        assertEquals(2, registers)
        pipe.clearWrites()
        ch.send(byteArrayOf(1))
        runCurrent()
        assertEquals(6, pipe.writes().single()[0].toInt())
        link.close()
    }
}
