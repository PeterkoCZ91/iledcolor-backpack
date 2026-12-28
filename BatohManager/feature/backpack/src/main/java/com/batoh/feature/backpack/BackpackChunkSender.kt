package com.batoh.feature.backpack

import com.batoh.core.data.bluetooth.UploadFailure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Sends the A952 data chunks of one programme and waits for their ACKs. Android-free, so the ACK
 * handling is unit-tested on the JVM. Failures are [UploadFailureException]s.
 */
internal class BackpackChunkSender(
    private val write: suspend (ByteArray) -> Boolean,
    private val resetAckState: () -> Unit,
    private val lastAckIndex: StateFlow<Int>,
    private val lastAckStatus: () -> Int,
    private val ackEvents: Flow<Pair<Int, Int>>,
    private val disconnect: () -> Unit,
    private val now: () -> Long,
    private val onDuplicateAck: (Int) -> Unit = {},
    private val ackTimeoutMs: Long = 2000
) {
    /**
     * [window] 1 is stop-and-wait, more is pipelined. [onProgress] gets the number of chunks done: after
     * each ACK with window 1, after each write (confirmed chunks so far) when pipelined.
     */
    suspend fun send(packets: List<ByteArray>, window: Int, onProgress: (Int) -> Unit) {
        if (window > 1) sendPipelined(packets, window, onProgress) else sendStopAndWait(packets, onProgress)
    }

    private suspend fun sendStopAndWait(packets: List<ByteArray>, onProgress: (Int) -> Unit) {
        for ((index, packet) in packets.withIndex()) {
            resetAckState()
            val written = write(packet)
            val acked = written && withTimeoutOrNull(ackTimeoutMs) { lastAckIndex.first { it == index } } != null
            chunkFailure(index, packets.size, written, acked, lastAckStatus())
                ?.let { throw UploadFailureException(it) }
            onProgress(index + 1)
        }
    }

    /**
     * Sends chunks with up to [window] unacknowledged. ACKs must arrive in order with status 1 (a gap or any other status aborts, a repeat is ignored), and 2 s without a new ACK is a stall. Any failure closes the link so
     * that late ACKs of in-flight chunks cannot leak into the next transfer.
     */
    private suspend fun sendPipelined(packets: List<ByteArray>, window: Int, onProgress: (Int) -> Unit) = coroutineScope {
        val total = packets.size
        val acked = AtomicInteger(0)
        val lastAckAt = AtomicLong(now())
        val rejected = AtomicReference<UploadFailure?>(null)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            ackEvents.collect { (index, status) ->
                val expected = acked.get()
                when {
                    status != 1 || index > expected -> rejected.compareAndSet(null, UploadFailure.ChunkRejected(index, total, status))
                    // The firmware sometimes repeats an ACK; a repeat of an already confirmed chunk is harmless.
                    index < expected -> onDuplicateAck(index)
                    else -> {
                        acked.incrementAndGet()
                        lastAckAt.set(now())
                    }
                }
            }
        }
        // Suspends until [done] holds; fails on a rejected ACK or when no ACK arrived in time.
        suspend fun await(done: () -> Boolean) {
            while (!done()) {
                rejected.get()?.let { throw UploadFailureException(it) }
                if (now() - lastAckAt.get() > ackTimeoutMs) throw UploadFailureException(UploadFailure.ChunkTimeout(acked.get(), total))
                delay(2)
            }
            rejected.get()?.let { throw UploadFailureException(it) }
        }
        try {
            for ((index, packet) in packets.withIndex()) {
                await { index - acked.get() < window }
                if (!write(packet)) throw UploadFailureException(UploadFailure.ChunkWriteFailed(index, total))
                onProgress(acked.get())
            }
            await { acked.get() >= total }
        } catch (e: Exception) {
            if (e !is CancellationException) disconnect()
            throw e
        } finally {
            collector.cancel()
        }
    }
}
