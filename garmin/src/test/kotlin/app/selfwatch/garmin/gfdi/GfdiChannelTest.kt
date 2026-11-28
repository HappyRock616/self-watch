/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package app.selfwatch.garmin.gfdi

import app.selfwatch.garmin.link.GfdiTransport
import app.selfwatch.garmin.link.LinkVersion
import app.selfwatch.model.result.Outcome
import app.selfwatch.model.result.SwError
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GfdiChannelTest {
    /** Frames in from a "watch" the test drives; frames out recorded. */
    private class FakeTransport : GfdiTransport {
        val inbox = Channel<ByteArray>(Channel.UNLIMITED)
        val sent = ArrayList<GfdiMessage>()
        override val incoming = inbox.receiveAsFlow()
        override suspend fun send(frame: ByteArray): Outcome<Unit> {
            (GfdiMessage.decodeFrame(frame) as? Outcome.Ok)?.let { sent += it.value }
            return Outcome.Ok(Unit)
        }
        override val maxPacket: Int = 4000
        override val version: LinkVersion = LinkVersion.V2
        override val reliable: Boolean = true
        override suspend fun close() { inbox.close() }
        fun watchSends(m: GfdiMessage) { inbox.trySend(m.toFrame()) }
    }

    private fun downloadAnswer(size: Int) = GfdiMessage.Response(GfdiId.DOWNLOAD_REQUEST, GfdiStatus.ACK, Bytes(GfdiReplies.DownloadStatus(0, size).encode()))

    @Test
    fun aLateAnswerIsNotTakenForTheNextRequest() = runTest {
        // A request times out; its answer then arrives while the next request with the same id waits. Taking it would
        // store file A's data under file B's name.
        val t = FakeTransport()
        val ch = GfdiChannel(t, backgroundScope)
        val first = ch.request(GfdiMessage.DownloadRequest(5), timeoutMs = 1_000)
        assertTrue((first as Outcome.Fail).error is SwError.Timeout)
        val second = async { ch.request(GfdiMessage.DownloadRequest(6), timeoutMs = 10_000) }
        runCurrent()
        t.watchSends(downloadAnswer(111)) // the late answer to file 5
        t.watchSends(downloadAnswer(222)) // the answer to file 6
        val r = (second.await() as Outcome.Ok).value
        assertEquals(222, GfdiReplies.DownloadStatus.parse(r.extra.toByteArray()).maxFileSize)
    }

    @Test
    fun aLostAnswerDropsAtMostOneLaterAnswer() = runTest {
        // If the watch never sends the timed-out answer, the next answer is dropped as "late" once; after that,
        // answers flow again instead of every later request failing.
        val t = FakeTransport()
        val ch = GfdiChannel(t, backgroundScope)
        assertTrue(ch.request(GfdiMessage.DownloadRequest(5), timeoutMs = 1_000) is Outcome.Fail) // answer lost
        val b = async { ch.request(GfdiMessage.DownloadRequest(6), timeoutMs = 1_000) }
        runCurrent()
        t.watchSends(downloadAnswer(222)) // B's answer, dropped as A's
        assertTrue(b.await() is Outcome.Fail)
        val c = async { ch.request(GfdiMessage.DownloadRequest(7), timeoutMs = 1_000) }
        runCurrent()
        t.watchSends(downloadAnswer(333))
        val r = (c.await() as Outcome.Ok).value
        assertEquals(333, GfdiReplies.DownloadStatus.parse(r.extra.toByteArray()).maxFileSize)
    }

    @Test
    fun fileChunksGoStraightToTheSink() = runTest {
        val t = FakeTransport()
        val ch = GfdiChannel(t, backgroundScope)
        val got = ArrayList<Int>()
        ch.chunkSink = { m -> got += m.offset }
        t.watchSends(GfdiMessage.FileTransferData(0, 0, 0, Bytes(ByteArray(10))))
        t.watchSends(GfdiMessage.FileTransferData(0, 0, 10, Bytes(ByteArray(10))))
        delay(10)
        assertEquals(listOf(0, 10), got)
    }
}
