/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.garmin.files

import app.selfwatch.garmin.FakeFile
import app.selfwatch.garmin.FakeWatch
import app.selfwatch.garmin.gfdi.GfdiChannel
import app.selfwatch.garmin.gfdi.GfdiMessage
import app.selfwatch.garmin.gfdi.SystemEventType
import app.selfwatch.garmin.link.LinkSelector
import app.selfwatch.model.fake.FakeBlePort
import app.selfwatch.model.result.Outcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileTransfersTest {
    private class Rig(val watch: FakeWatch, val transfers: FileTransfers)

    /** A V1 link to a fake watch, with incoming FILE_TRANSFER_DATA routed to the transfers as the session does. */
    private suspend fun TestScope.rig(files: List<FakeFile>, scope: CoroutineScope = backgroundScope): Rig {
        val port = FakeBlePort(maxWrite = 40)
        val watch = FakeWatch(scope, port, FakeWatch.Mode.V1, files)
        watch.start()
        val transport = (LinkSelector.open(port, scope) as Outcome.Ok).value
        val ch = GfdiChannel(transport, scope)
        val t = FileTransfers(ch)
        // As the session does: chunks straight from the reader; one no download waits for is answered.
        ch.chunkSink = { m -> if (!t.onChunk(m)) t.answerStray(m) }
        return Rig(watch, t)
    }

    @Test
    fun aDownloadThatTimesOutLetsTheWatchFinishThenTheNextOneWorks() = runTest {
        // Field capture 2026-11-27: our download gave up, the watch kept sending, and a bare NAK left it stuck for
        // 5.5 hours refusing every download. Now the rest of the file is accepted and the next download waits for it.
        val bytes = ByteArray(1_234) { (it * 7).toByte() }
        val r = rig(listOf(FakeFile(9, 32, 1, bytes)))
        r.watch.pauseBeforeChunk = 300 to 40_000L // the watch stalls longer than our 30 s chunk wait
        val first = r.transfers.download(9, 10_000)
        assertTrue((first as Outcome.Fail).error is app.selfwatch.model.result.SwError.Timeout)
        assertTrue("the watch may still be sending", r.transfers.isDraining)
        // Asked again right away: waits for the watch to finish the old transfer, then downloads cleanly.
        val second = (r.transfers.download(9, 10_000) as Outcome.Ok).value
        assertArrayEquals(bytes, second)
        assertFalse(r.transfers.isDraining)
        val naks = r.watch.fromPhone.filterIsInstance<GfdiMessage.Response>()
            .filter { it.originalId == app.selfwatch.garmin.gfdi.GfdiId.FILE_TRANSFER_DATA && it.status != app.selfwatch.garmin.gfdi.GfdiStatus.ACK }
        assertTrue("never a bare NAK", naks.isEmpty())
    }

    @Test
    fun aSmallerFileThanListedIsRefused() = runTest {
        // A size below the directory's means the answer is not for this file (a late answer to another request).
        val r = rig(listOf(FakeFile(9, 32, 1, ByteArray(500))))
        val f = r.transfers.download(9, 10_000, minSize = 600)
        assertTrue(f is Outcome.Fail)
    }

    @Test
    fun downloadsAFileInChunks() = runTest {
        val bytes = ByteArray(1_234) { (it * 13).toByte() }
        val r = rig(listOf(FakeFile(9, 32, 1, bytes)))
        val progress = ArrayList<Int>()
        val got = (r.transfers.download(9, 10_000) { done, _ -> progress.add(done) } as Outcome.Ok).value
        assertArrayEquals(bytes, got)
        assertEquals((1..12).map { it * 100 } + 1_234, progress)
    }

    @Test
    fun refusesMissingAndOversizedFiles() = runTest {
        val r = rig(listOf(FakeFile(9, 32, 1, ByteArray(500))))
        assertTrue(r.transfers.download(8, 10_000) is Outcome.Fail)
        assertTrue(r.transfers.download(9, 100) is Outcome.Fail)
    }

    @Test
    fun crcMismatchFails() = runTest {
        val r = rig(listOf(FakeFile(9, 32, 1, ByteArray(500) { 1 })))
        r.watch.corruptChunk = 9 to 200
        assertTrue(r.transfers.download(9, 10_000) is Outcome.Fail)
        // The next download is clean.
        assertTrue(r.transfers.download(9, 10_000) is Outcome.Ok)
    }

    @Test
    fun archiveSetsTheFlag() = runTest {
        val r = rig(emptyList())
        assertEquals(Outcome.Ok(Unit), r.transfers.archive(12))
        assertEquals(listOf(12), r.watch.archived)
    }

    @Test
    fun uploadSkeletonFollowsTheReferenceFlow() = runTest {
        val r = rig(emptyList())
        r.transfers.maxPacketSize = 64
        val prg = ByteArray(700) { (it * 5).toByte() }
        val index = (r.transfers.upload(prg, 255, 17) as Outcome.Ok).value
        assertEquals(20, index)
        assertArrayEquals(prg, r.watch.uploaded.toByteArray())
        delay(100)
        val sent = r.watch.fromPhone
        assertTrue(sent.any { it is GfdiMessage.CreateFile && it.dataType == 255 && it.subType == 17 && it.size == 700 })
        assertTrue(sent.filterIsInstance<GfdiMessage.FileTransferData>().all { it.data.size <= 64 - 13 })
        assertEquals(SystemEventType.SYNC_COMPLETE, (sent.last { it is GfdiMessage.SystemEvent } as GfdiMessage.SystemEvent).type)
    }
}
