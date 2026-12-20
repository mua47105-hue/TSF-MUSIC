package com.tsf.music.core.search

import com.tsf.music.core.model.Track
import com.tsf.music.core.model.TrackSource
import com.tsf.music.core.network.AbortSignal
import com.tsf.music.core.network.NetworkRuntime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test

/** B26 ytAppend controller single-flight/retry/end/stale-gen locks (R8-P3). */
class SearchYtAppendTest {
    private class TestPorts(
        val fetches: MutableList<String>,
        val busyList: MutableList<Boolean>,
        initialRows: List<Track>,
        val page: suspend (String) -> YtAppendPage,
    ) : YtAppendPorts {
        var curCont: String? = "CONT_1"
        var curRows: List<Track> = initialRows
        var curState: YtAppendState = YtAppendState(hasMore = true, endNote = null)
        var curGen: Int = 1
        override suspend fun fetchMore(cont: String, signal: AbortSignal?): YtAppendPage {
            fetches.add(cont)
            return page(cont)
        }

        override fun getCont(): String? = curCont
        override fun setCont(c: String?) {
            curCont = c
        }

        override fun getRows(): List<Track> = curRows
        override fun publishRows(rows: List<Track>) {
            curRows = rows
        }

        override fun publishState(s: YtAppendState) {
            curState = s
        }

        override fun isCurrentGen(gen: Int): Boolean = gen == curGen
        override fun getSignal(): AbortSignal? = null
        override var setBusy: ((Boolean) -> Unit)? = { busyList.add(it) }
    }

    private fun mkTrack(id: String, title: String, artist: String) = Track(
        id = id,
        title = title,
        artist = artist,
        artwork = "",
        duration = 200.0,
        source = TrackSource.YOUTUBE,
    )

    private fun pageTrack(n: Int) = mkTrack("p$n", "Page Track $n", "Artist $n")

    private fun harness(page: suspend (String) -> YtAppendPage): Pair<YtAppendController, TestPorts> {
        val ports = TestPorts(ArrayList(), ArrayList(), listOf(mkTrack("r1", "Row One", "A")), page)
        return YtAppendController(ports) to ports
    }

    @BeforeEach
    fun setUp() {
        NetworkRuntime.resetForTests()
    }

    @AfterEach
    fun tearDown() {
        NetworkRuntime.resetForTests()
    }

    @Test
    @DisplayName("B26: single-flight shares one fetch per generation; productive append advances token, merges, clears stale note")
    fun b26SingleFlightAndProductiveAppend() = runBlocking {
        val gate = CompletableDeferred<YtAppendPage>()
        val (ctrl, h) = harness { gate.await() }
        val p1 = ctrl.append(1)
        val p2 = ctrl.append(1, silent = true) // eager top-up racing the scroll
        gate.complete(YtAppendPage(listOf(pageTrack(1)), continuation = "CONT_2"))
        p1.await()
        p2.await()
        assertEquals(listOf("CONT_1"), h.fetches)
        assertEquals(listOf("r1", "p1"), h.curRows.map { it.id })
        assertEquals("CONT_2", h.curCont)
        assertEquals(YtAppendState(hasMore = true, endNote = null), h.curState)
        assertEquals(listOf(true, false), h.busyList) // busy only from the non-silent caller

        // productive append clears a stale retry note
        val (ctrl2, h2) = harness { YtAppendPage(listOf(pageTrack(2)), continuation = "CONT_2") }
        h2.curCont = "CONT_1"
        h2.curState = YtAppendState(hasMore = true, endNote = YT_RETRY_NOTE)
        ctrl2.append(1).await()
        assertEquals("CONT_2", h2.curCont)
        assertEquals(listOf("r1", "p2"), h2.curRows.map { it.id })
        assertEquals(YtAppendState(hasMore = true, endNote = null), h2.curState)
    }

    @Test
    @DisplayName("B26: end of catalog is honest; transport failure keeps token and retry note, retry clears it")
    fun b26EndAndTransportFailure() = runBlocking {
        val (endCtrl, endH) = harness { YtAppendPage(listOf(pageTrack(3))) } // no continuation
        endCtrl.append(1).await()
        assertNull(endH.curCont)
        assertEquals(YtAppendState(hasMore = false, endNote = YT_END_NOTE), endH.curState)
        assertEquals("That's everything YouTube found", YT_END_NOTE)

        var fail = true
        val (retryCtrl, retryH) = harness {
            if (fail) {
                YtAppendPage(tracks = emptyList(), error = true)
            } else {
                YtAppendPage(listOf(pageTrack(4)), continuation = "CONT_2")
            }
        }
        retryCtrl.append(1).await()
        assertEquals("CONT_1", retryH.curCont)
        assertEquals(YtAppendState(hasMore = true, endNote = YT_RETRY_NOTE), retryH.curState)
        assertEquals("Couldn't load more — check your connection", YT_RETRY_NOTE)

        fail = false
        retryCtrl.append(1).await()
        assertEquals(listOf("r1", "p4"), retryH.curRows.map { it.id })
        assertNull(retryH.curState.endNote)
    }

    @Test
    @DisplayName("B26: stale generation publishes nothing; busy suppressed on silent; new generation never queues behind doomed walk")
    fun b26StaleGenAndNewGenNotQueued() = runBlocking {
        // stale generation publishes NOTHING
        val gate = CompletableDeferred<YtAppendPage>()
        val (staleCtrl, staleH) = harness { gate.await() }
        val staleP = staleCtrl.append(1)
        staleH.curGen = 2 // user typed a new query while the page was in flight
        gate.complete(YtAppendPage(listOf(pageTrack(5)), continuation = "CONT_2"))
        staleP.await()
        assertEquals(listOf("r1"), staleH.curRows.map { it.id })
        assertEquals("CONT_1", staleH.curCont)
        assertEquals(YtAppendState(hasMore = true, endNote = null), staleH.curState)

        // busy spinner skipped for silent appends
        val (silentCtrl, silentH) = harness { YtAppendPage(listOf(pageTrack(7))) }
        silentCtrl.append(1, silent = true).await()
        assertTrue(silentH.busyList.isEmpty())

        // new generation fires immediately, then late gen-1 page is stale-swallowed
        val gate1 = CompletableDeferred<YtAppendPage>()
        val started1 = CompletableDeferred<Unit>()
        var call = 0
        val (ctrl, h) = harness {
            call += 1
            if (call == 1) {
                started1.complete(Unit)
                gate1.await()
            } else {
                YtAppendPage(listOf(pageTrack(9)), continuation = "CONT_3")
            }
        }
        val doomed = ctrl.append(1)
        started1.await()
        h.curGen = 2
        ctrl.append(2, silent = true).await()
        assertEquals("CONT_3", h.curCont)
        assertEquals(listOf("r1", "p9"), h.curRows.map { it.id })
        gate1.complete(YtAppendPage(listOf(pageTrack(8)), continuation = "CONT_X"))
        doomed.await()
        assertEquals(listOf("r1", "p9"), h.curRows.map { it.id })
        assertEquals("CONT_3", h.curCont)
    }
}
