package com.nuvio.tv.xr.update

import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import com.google.gson.Gson
import com.nuvio.tv.data.local.CachedNextUpItem
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class XrStoredDataTest {
    @get:Rule val folder = TemporaryFolder()

    private fun file(name: String, text: String) = File(folder.root, name).apply { writeText(text) }

    @Test
    fun cachesWithoutTheirFieldsAreDroppedAndOthersStay() {
        val item = CachedNextUpItem("tt1", "series", "Show", null, null, null, "tt1:1:2", 1, 2, null, thumbnail = null,
            lastWatched = 1L, sortTimestamp = 1L)
        val good = file("nextup_1.json", Gson().toJson(listOf(item)))
        file("nextup_2.json", """[{"A":true,"a":"xrtest1","b":"series","c":"XR Test Series","g":"xrtest1:1:6","h":1,"r":[]}]""")
        file("inprogress_1.json", """[{"a":"xrtest1","b":"movie","c":"Film","g":"xrtest1","r":[]}]""")
        file("nextup_3.json", Gson().toJson(listOf(item)).replace(""""genres":[],""", ""))  // a field an update added
        file("premieres_1.json", """[{"a":"tt1","j":5}]""")
        file("nextup_4.json", "[{")
        val empty = file("inprogress_2.json", "[]")
        file("premieres_2.json", "")
        val seeds = file("nonextup_1.json", """{"a":5}""")  // a plain map, no field names

        assertEquals(setOf("nextup_2.json", "nextup_3.json", "nextup_4.json", "inprogress_1.json", "premieres_1.json", "premieres_2.json"),
            XrStoredData.dropUnreadableCaches(folder.root).toSet())
        assertTrue(listOf(good, empty, seeds).all { it.exists() })
        assertEquals(emptyList(), XrStoredData.dropUnreadableCaches(File(folder.root, "none")))
    }

    @Test
    fun queuedMarksGetTheirNamesBackOnce() {
        val progress = stringSetPreferencesKey("progress_upserts")
        val watched = stringSetPreferencesKey("watched_upserts")
        val deletes = stringSetPreferencesKey("progress_deletes")
        val other = stringPreferencesKey("other")
        val new = """{"key":"k2","progress":{"contentId":"tt2"}}"""
        val queue = File(folder.root, "watch_state_pending_mutations_p2.preferences_pb")
        val before = preferencesOf(progress to setOf("""{"a":"k1","b":{"contentId":"tt1"}}""", new, "{}", "broken"),
            watched to setOf("""{"a":{"contentId":"tt1","season":1},"b":{"contentId":"tt1"}}"""),
            deletes to setOf("k3"), other to "x")
        runBlocking { queue.writeBytes(okio.Buffer().also { PreferencesSerializer.writeTo(before, it) }.readByteArray()) }
        val backup = file("${queue.name}.bak", "old")

        assertEquals(2 + 2, XrStoredData.translateQueues(folder.root), "two translated, two unreadable ones dropped")
        val after = runBlocking { PreferencesSerializer.readFrom(okio.Buffer().write(queue.readBytes())) }
        assertEquals(setOf("""{"key":"k1","progress":{"contentId":"tt1"}}""", new), after[progress])
        assertEquals(setOf("""{"key":{"contentId":"tt1","season":1},"item":{"contentId":"tt1"}}"""), after[watched])
        assertEquals(setOf("k3"), after[deletes])
        assertEquals("x", after[other])
        assertFalse(backup.exists())

        val bytes = queue.readBytes().toList()
        assertEquals(0, XrStoredData.translateQueues(folder.root))
        assertEquals(bytes, queue.readBytes().toList(), "nothing to do: the file is not touched")
    }

    @Test
    fun brokenQueueFileIsLeftAlone() {
        val queue = file("watch_state_pending_mutations.preferences_pb", "not a protobuf")
        assertEquals(0, XrStoredData.translateQueues(folder.root))
        assertTrue(queue.exists())
        assertNull(XrStoredData.withFullNames("""{"a":1}""", "item"))
        val renamedByUpstream = """{"key":"k","entry":{}}"""
        assertEquals(renamedByUpstream, XrStoredData.withFullNames(renamedByUpstream, "item"))
    }
}
