/*
 * Copyright (C) 2026 Self Watch contributors
 *
 * This program is free software: you can redistribute it and/or modify it under the terms of the
 * GNU Affero General Public License as published by the Free Software Foundation, either version 3
 * of the License, or (at your option) any later version. See the LICENSE file.
 */
package app.selfwatch.garmin.gfdi

import app.selfwatch.garmin.link.GfdiTransport
import app.selfwatch.model.log.SwLog
import app.selfwatch.model.result.Outcome
import app.selfwatch.model.result.SwError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * GFDI messages over a [GfdiTransport]. RESPONSEs that answer an outstanding [request] complete it;
 * every other message (including unmatched responses) goes to [incoming]. Frames that fail the length
 * or CRC check are logged and dropped.
 *
 * @param inboxCapacity bound on undelivered messages; the transport reader waits when it is full.
 */
public class GfdiChannel(
    private val transport: GfdiTransport,
    scope: CoroutineScope,
    inboxCapacity: Int = 64,
) {
    private val inbox = Channel<GfdiMessage>(inboxCapacity)
    private val requestLock = Mutex()
    private val pendingLock = Any()
    private var pendingId: Int = -1
    private var pendingAccept: ((GfdiMessage.Response) -> Boolean)? = null
    private var pending: CompletableDeferred<GfdiMessage.Response?>? = null

    /** Message ids whose request timed out: the next response with that id is the late one and is dropped. */
    private val late = HashMap<Int, Int>()

    /** Ids for which an answer was dropped as late (see [request] for why this stops a chain of drops). */
    private val droppedLate = HashSet<Int>()

    /**
     * Receives FILE_TRANSFER_DATA straight from the reader, ahead of every other message, so file chunks never wait
     * behind slow handlers (field capture 2026-11-27: a chunk queued 8 s behind web requests and its download had
     * already given up). Must not block. Null: chunks go to [incoming] like other messages.
     */
    @Volatile
    public var chunkSink: (suspend (GfdiMessage.FileTransferData) -> Unit)? = null

    /** Messages from the watch that are not answers to [request]. Completes when the link closes. */
    public val incoming: Flow<GfdiMessage> = inbox.receiveAsFlow()

    /** The underlying transport. */
    public val link: GfdiTransport get() = transport

    init {
        scope.launch {
            try {
                transport.incoming.collect { frame ->
                    when (val m = GfdiMessage.decodeFrame(frame)) {
                        is Outcome.Fail -> SwLog.w(TAG, "dropped frame: ${m.error}")
                        is Outcome.Ok -> route(m.value)
                    }
                }
            } finally {
                inbox.close()
                synchronized(pendingLock) { pending }?.complete(null)
            }
        }
    }

    private suspend fun route(m: GfdiMessage) {
        if (m is GfdiMessage.FileTransferData) {
            chunkSink?.let { it(m); return }
        }
        if (m is GfdiMessage.Response) {
            var wasLate = false
            val d = synchronized(pendingLock) {
                when {
                    // The watch answers in order: a request that timed out gets its answer before the next one does.
                    // Taking it as the next request's answer could store one file's data under another's name.
                    late.remove(m.originalId) != null -> {
                        droppedLate += m.originalId
                        wasLate = true
                        null
                    }
                    pendingId == m.originalId && pendingAccept?.invoke(m) != false -> pending.also { pending = null; pendingId = -1 }
                    else -> null
                }
            }
            if (wasLate) {
                SwLog.w(TAG, "dropped a late answer to GFDI ${m.originalId} (its request had timed out)")
                return
            }
            if (d != null) {
                d.complete(m)
                return
            }
        }
        inbox.send(m)
    }

    /** Sends [m] without waiting for an answer. */
    public suspend fun send(m: GfdiMessage): Outcome<Unit> {
        SwLog.d(TAG) { "-> ${m.id} $m" }
        return transport.send(m.toFrame())
    }

    /** Sends [m] and waits up to [timeoutMs] for the RESPONSE to it. Requests run one at a time. */
    public suspend fun request(
        m: GfdiMessage,
        timeoutMs: Long = 5_000,
        accept: ((GfdiMessage.Response) -> Boolean)? = null,
    ): Outcome<GfdiMessage.Response> = requestLock.withLock {
        val d = CompletableDeferred<GfdiMessage.Response?>()
        synchronized(pendingLock) {
            pendingId = m.id
            pendingAccept = accept
            pending = d
        }
        val sent = send(m)
        if (sent is Outcome.Fail) {
            clearPending(d)
            return@withLock sent
        }
        var r = withTimeoutOrNull(timeoutMs) { d.await() ?: CLOSED }
        synchronized(pendingLock) {
            if (pending === d) {
                pending = null
                pendingId = -1
            }
            if (r == null) {
                if (d.isCompleted) {
                    // The answer came in just as the wait ended: it is ours, not late.
                    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                    r = d.getCompleted() ?: CLOSED
                } else if (droppedLate.remove(m.id)) {
                    // We already dropped one answer to this id as "late": if that was really this request's answer
                    // (the watch never sent the late one), marking again would drop every answer after it.
                } else {
                    late[m.id] = 1
                }
            }
        }
        when {
            r == null -> Outcome.Fail(SwError.Timeout("response to GFDI ${m.id}"))
            r === CLOSED -> Outcome.Fail(SwError.Io("link closed"))
            else -> Outcome.Ok(r)
        }
    }

    private fun clearPending(d: CompletableDeferred<GfdiMessage.Response?>) {
        synchronized(pendingLock) {
            if (pending === d) {
                pending = null
                pendingId = -1
            }
        }
    }

    /** Sends a status reply to message [id]. */
    public suspend fun reply(id: Int, status: GfdiStatus = GfdiStatus.ACK, extra: ByteArray = ByteArray(0)): Outcome<Unit> =
        send(GfdiMessage.Response(id, status, Bytes(extra)))

    private companion object {
        const val TAG = "garmin.gfdi"
        val CLOSED = GfdiMessage.Response(-1, GfdiStatus.UNKNOWN)
    }
}
