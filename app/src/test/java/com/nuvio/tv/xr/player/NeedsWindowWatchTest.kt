package com.nuvio.tv.xr.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest

@OptIn(ExperimentalCoroutinesApi::class)
class NeedsWindowWatchTest {
    private val needs = MutableStateFlow(false)
    private var left = 0
    private var exits = 0
    private val watch = NeedsWindowWatch(leave = { left++ }, exit = { exits++ })

    private fun TestScope.start() {
        backgroundScope.launch { watch.watch(needs) }
        runCurrent()
    }

    private fun TestScope.pass(ms: Long) {
        advanceTimeBy(ms)
        runCurrent()
    }

    @Test
    fun `leaves once it has held`() = runTest {
        start()
        needs.value = true
        pass(299)
        assertEquals(0, left)
        pass(1)
        assertEquals(1, left)
    }

    @Test
    fun `BL62 B just after the end waits for the next-episode card`() = runTest {
        start()
        needs.value = true
        watch.onExit()  // before the watch has even seen it
        pass(100)
        watch.onExit()
        needs.value = false  // the card shows
        pass(1_000)
        assertEquals(0, left)
        assertEquals(0, exits)
    }

    @Test
    fun `BL62 Exit just after the end is done when the next-episode card shows`() = runTest {
        start()
        needs.value = true
        watch.onExit(button = true)
        pass(100)
        watch.onExit()  // a B after it takes nothing back
        needs.value = false  // the card shows
        pass(1_000)
        assertEquals(1, exits)
        assertEquals(0, left)
        needs.value = true  // the click is used up
        pass(100)
        needs.value = false
        pass(1_000)
        assertEquals(1, exits)
    }

    @Test
    fun `BL62 Exit just after the end leaves once when nothing follows`() = runTest {
        start()
        needs.value = true
        pass(100)
        watch.onExit(button = true)
        pass(1_000)
        assertEquals(1, left)
        needs.value = false
        pass(1_000)
        assertEquals(0, exits)
    }

    @Test
    fun `BL62 B just after the end leaves once when nothing follows`() = runTest {
        start()
        needs.value = true
        pass(100)
        watch.onExit()
        assertEquals(0, left)
        pass(1_000)
        assertEquals(1, left)
    }

    @Test
    fun `where nothing leaves by itself B does at once`() = runTest {
        needs.value = true  // the theater opened on a film that had ended
        start()
        pass(1_000)
        assertEquals(0, left)
        watch.onExit()
        assertEquals(1, left)
    }
}
