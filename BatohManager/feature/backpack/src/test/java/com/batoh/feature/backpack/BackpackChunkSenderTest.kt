package com.batoh.feature.backpack

import com.batoh.core.data.bluetooth.UploadFailure
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BackpackChunkSenderTest {
    /** A fake panel: records writes, lets a test send ACKs and move the clock. */
    private class Panel {
        val written = mutableListOf<Int>()
        val progress = mutableListOf<Int>()
        val duplicates = mutableListOf<Int>()
        val ackEvents = MutableSharedFlow<Pair<Int, Int>>(extraBufferCapacity = 64)
        val lastIndex = MutableStateFlow(-1)
        var lastStatus = -1
        var disconnects = 0
        var clock = 0L
        var onWrite: (Int) -> Boolean = { true }

        fun ack(index: Int, status: Int = 1) {
            lastStatus = status
            lastIndex.value = index
            ackEvents.tryEmit(index to status)
        }

        fun sender(ackTimeoutMs: Long = 2000) = BackpackChunkSender(
            write = { val i = it[0].toInt(); written += i; onWrite(i) },
            resetAckState = { lastIndex.value = -1; lastStatus = -1 },
            lastAckIndex = lastIndex,
            lastAckStatus = { lastStatus },
            ackEvents = ackEvents,
            disconnect = { disconnects++ },
            now = { clock },
            onDuplicateAck = { duplicates += it },
            ackTimeoutMs = ackTimeoutMs,
        )

        suspend fun send(count: Int, window: Int, ackTimeoutMs: Long = 2000): UploadFailure? = try {
            sender(ackTimeoutMs).send(List(count) { byteArrayOf(it.toByte()) }, window) { progress += it }
            null
        } catch (e: UploadFailureException) {
            e.failure
        }
    }

    private fun test(block: suspend kotlinx.coroutines.CoroutineScope.() -> Unit) =
        runBlocking { withTimeout(5000) { block() } }

    private suspend fun settle() = repeat(5) { delay(5); yield() }

    @Test fun windowLimitsUnacknowledgedChunks() = test {
        val panel = Panel()
        val result = async(start = CoroutineStart.UNDISPATCHED) { panel.send(4, window = 2) }
        settle()
        assertEquals(listOf(0, 1), panel.written)
        panel.ack(0)
        settle()
        assertEquals(listOf(0, 1, 2), panel.written)
        panel.ack(1)
        settle()
        assertEquals(listOf(0, 1, 2, 3), panel.written)
        panel.ack(2)
        settle()
        assertFalse("every chunk has to be confirmed", result.isCompleted)
        panel.ack(3)
        assertNull(result.await())
        assertEquals(0, panel.disconnects)
    }

    @Test fun repeatedAckDoesNotOpenTheWindow() = test {
        val panel = Panel()
        val result = async(start = CoroutineStart.UNDISPATCHED) { panel.send(4, window = 2) }
        settle()
        panel.ack(0)
        panel.ack(0)
        settle()
        assertEquals(listOf(0, 1, 2), panel.written)
        assertEquals(listOf(0), panel.duplicates)
        assertFalse(result.isCompleted)
        result.cancelAndJoin()
    }

    @Test fun gapInAcksAbortsAndDisconnects() = test {
        val panel = Panel()
        panel.onWrite = { if (it == 1) panel.ack(1); true }
        assertEquals(UploadFailure.ChunkRejected(1, 4, 1), panel.send(4, window = 2))
        assertEquals(1, panel.disconnects)
    }

    @Test fun rejectedStatusAbortsAndDisconnects() = test {
        val panel = Panel()
        panel.onWrite = { panel.ack(it, status = if (it == 1) 2 else 1); true }
        assertEquals(UploadFailure.ChunkRejected(1, 4, 2), panel.send(4, window = 2))
        assertEquals(listOf(0, 1), panel.written)
        assertEquals(1, panel.disconnects)
    }

    @Test fun failedWriteAbortsAndDisconnects() = test {
        val panel = Panel()
        panel.onWrite = { if (it == 2) false else { panel.ack(it); true } }
        assertEquals(UploadFailure.ChunkWriteFailed(2, 4), panel.send(4, window = 2))
        assertEquals(1, panel.disconnects)
    }

    @Test fun silenceIsAStallOfTheFirstUnconfirmedChunk() = test {
        val panel = Panel()
        val result = async(start = CoroutineStart.UNDISPATCHED) { panel.send(4, window = 2) }
        panel.clock = 1500
        panel.ack(0)
        settle()
        panel.clock = 3500
        settle()
        assertFalse("the ACK restarted the 2 s", result.isCompleted)
        panel.clock = 3501
        assertEquals(UploadFailure.ChunkTimeout(1, 4), result.await())
        assertEquals(1, panel.disconnects)
    }

    @Test fun cancelStopsSendingAndLeavesTheLinkToTheCaller() = test {
        val panel = Panel()
        val job = launch(start = CoroutineStart.UNDISPATCHED) { panel.send(4, window = 2) }
        settle()
        job.cancelAndJoin()
        panel.ack(0)
        settle()
        assertEquals(listOf(0, 1), panel.written)
        assertEquals(0, panel.disconnects)
        assertEquals(0, panel.ackEvents.subscriptionCount.value)
    }

    @Test fun stopAndWaitSendsOneChunkPerAck() = test {
        val panel = Panel()
        val result = async(start = CoroutineStart.UNDISPATCHED) { panel.send(2, window = 1) }
        settle()
        assertEquals(listOf(0), panel.written)
        panel.ack(0)
        settle()
        assertEquals(listOf(0, 1), panel.written)
        panel.ack(0) // late repeat of the previous chunk
        settle()
        assertFalse(result.isCompleted)
        panel.ack(1)
        assertNull(result.await())
        assertEquals(listOf(1, 2), panel.progress)
    }

    @Test fun stopAndWaitFailures() = test {
        val rejected = Panel().apply { onWrite = { ack(it, status = 0); true } }
        assertEquals(UploadFailure.ChunkRejected(0, 2, 0), rejected.send(2, window = 1))
        val refused = Panel().apply { onWrite = { false } }
        assertEquals(UploadFailure.ChunkWriteFailed(0, 2), refused.send(2, window = 1))
        val silent = Panel()
        assertEquals(UploadFailure.ChunkTimeout(0, 2), silent.send(2, window = 1, ackTimeoutMs = 20))
        // Unlike the pipelined sender, stop-and-wait does not close the link itself.
        assertTrue(listOf(rejected, refused, silent).all { it.disconnects == 0 })
    }

    @Test fun onlyStagesWithDataOnTheWayResetTheLinkOnCancel() {
        assertEquals(listOf(UploadStage.Sending, UploadStage.Finishing), UploadStage.values().filter { it.cancelResetsLink() })
    }
}
