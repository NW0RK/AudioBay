package com.audiobookbay.app

import com.audiobookbay.app.data.remote.TorBoxApi
import com.audiobookbay.app.data.remote.TorBoxException
import com.audiobookbay.app.data.remote.objectOrNull
import com.audiobookbay.app.data.remote.text
import com.audiobookbay.app.data.storage.normalizeTorBoxKey
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class TorBoxApiTest {
    private val api = TorBoxApi(OkHttpClient(), Json { ignoreUnknownKeys = true })

    @Test fun unwrapsSuccessfulEnvelopesAndRejectsFailures() {
        val data = api.parseEnvelope("""{"success":true,"data":{"torrent_id":42}}""", 200)
        assertEquals(42L, data.text("torrent_id")?.toLong())

        val rejected = assertThrows(TorBoxException::class.java) {
            api.parseEnvelope("""{"success":false,"error":"BAD_TOKEN"}""", 200)
        }
        assertEquals("TorBox rejected the API key. Check it in Settings.", rejected.message)
        assertTrue(rejected.status == 200)

        val busy = assertThrows(TorBoxException::class.java) {
            api.parseEnvelope("""{"success":false,"error":"RATE_LIMIT"}""", 429)
        }
        assertEquals("TorBox is busy. Try again in a few minutes.", busy.message)
    }

    /** Server-side fetching is finished only when TorBox says the files are present and complete. */
    @Test fun treatsOnlyPresentAndFinishedDownloadsAsReady() {
        val finished = torrent("""{"id":7,"hash":"ABC123","name":"Dune","size":900,"download_present":true,
            "download_finished":true,"progress":1.0,"download_state":"completed",
            "files":[{"id":1,"name":"Dune/01.mp3","size":900}]}""")
        assertTrue(finished.ready)
        assertEquals("abc123", finished.hash)
        assertEquals(listOf("Dune/01.mp3"), finished.files.map { it.name })

        val downloading = torrent("""{"id":7,"hash":"abc","name":"Dune","download_present":true,
            "download_finished":false,"progress":0.4,"download_state":"downloading",
            "files":[{"id":1,"name":"01.mp3","size":900}]}""")
        assertFalse(downloading.ready)
        assertEquals(0.4f, downloading.progress, 0.0001f)

        val unpacked = torrent("""{"id":7,"hash":"abc","name":"Dune","download_present":false,
            "download_finished":false,"download_state":"completed","files":[{"id":1,"name":"01.mp3","size":900}]}""")
        assertFalse("A state name alone must never count as ready", unpacked.ready)
    }

    @Test fun parsesNumericFieldsSentAsStringsAndIgnoresBrokenEntries() {
        val torrents = api.parseTorrents(Json.parseToJsonElement("""[
            {"id":9,"hash":"aa","name":"Book","size":"1234","progress":"0.25","seeds":"3","peers":"2","eta":"60",
             "download_present":true,"download_finished":true,
             "files":[{"id":"11","name":"a.mp3","size":"1234"}]},
            {"id":null,"name":"no id"},
            "not-an-object"
        ]"""))
        assertEquals(1, torrents.size)
        val torrent = torrents.single()
        assertEquals(1234L, torrent.sizeBytes)
        assertEquals(0.25f, torrent.progress, 0.0001f)
        assertEquals(3, torrent.seeds)
        assertEquals(60L, torrent.eta)
        assertEquals(11L, torrent.files.single().id)
    }

    @Test fun acceptsMissingDataWithoutCrashing() {
        assertNull(api.parseEnvelope("""{"success":true}""", 200).objectOrNull())
        assertNull(api.parseEnvelope("""{"success":true,"data":null}""", 200).text("anything"))
        assertNull("A torrent without an id is not a usable entry", api.torrentById(Json.parseToJsonElement("""{"name":"no id"}""")))
    }

    @Test fun labelsPlansInWordsAndReadsSingleObjectsOrArrays() {
        assertEquals("Free plan", api.planLabel("0"))
        assertEquals("Pro plan", api.planLabel("2"))
        assertEquals("Standard plan", api.planLabel("standard"))
        assertEquals("Community", api.planLabel("community"))

        val single = api.torrentById(Json.parseToJsonElement("""{"id":5,"name":"a","files":[]}"""))
        val inArray = api.torrentById(Json.parseToJsonElement("""[{"id":6,"name":"b","files":[]}]"""))
        assertEquals(5L, single?.id)
        assertEquals(6L, inArray?.id)
    }

    private fun torrent(body: String) = api.parseTorrents(Json.parseToJsonElement("[$body]")).single()
}
