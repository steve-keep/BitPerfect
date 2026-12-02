package com.bitperfect.core.services

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bitperfect.core.models.DriveOffset
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.respondError
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DriveOffsetRepositoryTest {

    private lateinit var context: Context

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("calibrated_offsets_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        File(context.cacheDir, "drive_offsets_cache.json").delete()
    }

    private fun createOfflineRepository(): DriveOffsetRepository {
        val client = HttpClient(MockEngine { _ ->
            respondError(HttpStatusCode.ServiceUnavailable)
        }) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
            }
        }
        return DriveOffsetRepository(context, client)
    }

    @Test
    fun `saveCalibratedOffset persists offset and increments offsetRevision even when offsets cache is null`() {
        val repository = createOfflineRepository()
        assertNull(repository.offsets.value)
        assertEquals(0, repository.offsetRevision.value)

        repository.saveCalibratedOffset(" VIRTUAL ", " CD-ROM SIMULATOR ", 667)

        assertEquals(1, repository.offsetRevision.value)
        val found = repository.findOffset("virtual", "cd-rom simulator")
        assertNotNull(found)
        assertEquals(667, found?.offset)
    }

    @Test
    fun `initialize loads cached offsets and marks isLoaded true even offline`() = runTest {
        val repository = createOfflineRepository()
        assertFalse(repository.isLoaded.value)
        File(context.cacheDir, "drive_offsets_cache.json").writeText(
            """
            {
              "generated_at": "2026-01-01T00:00:00Z",
              "drives": [
                {
                  "drive": "PIONEER BD-RW BDR-XD07B",
                  "vendor": "PIONEER",
                  "product": "BD-RW BDR-XD07B",
                  "offset": 667,
                  "submissions": 100,
                  "agreement": 100
                }
              ]
            }
            """.trimIndent()
        )

        repository.initialize()

        assertTrue(repository.isLoaded.value)
        val match = repository.findOffset("Pioneer", "bd-rw bdr-xd07b")
        assertEquals(667, match?.offset)
    }

    @Test
    fun `initialize marks isLoaded true offline with no cache`() = runTest {
        val repository = createOfflineRepository()
        assertFalse(repository.isLoaded.value)

        repository.initialize()

        assertTrue(repository.isLoaded.value)
        assertNull(repository.offsets.value)
    }

    @Test
    fun `initialize updates cache from network response`() = runTest {
        val client = HttpClient(MockEngine { _ ->
            respond(
                content = """
                    {
                      "generated_at": "2026-02-01T00:00:00Z",
                      "drives": [
                        {
                          "drive": "HL-DT-ST DVDRAM GP65NB60",
                          "vendor": "HL-DT-ST",
                          "product": "DVDRAM GP65NB60",
                          "offset": 6,
                          "submissions": 50,
                          "agreement": 100
                        }
                      ]
                    }
                """.trimIndent(),
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Plain.toString())
            )
        }) {
            install(ContentNegotiation) {
                json(Json { ignoreUnknownKeys = true })
                json(Json { ignoreUnknownKeys = true }, contentType = ContentType.Text.Plain)
            }
        }
        val repository = DriveOffsetRepository(context, client)

        repository.initialize()

        assertTrue(repository.isLoaded.value)
        assertEquals(6, repository.findOffset("HL-DT-ST", "DVDRAM GP65NB60")?.offset)
        assertTrue(File(context.cacheDir, "drive_offsets_cache.json").exists())
    }

    @Test
    fun `findOffset returns entry with null offset when drive lacks database offset`() {
        val repository = createOfflineRepository()
        @Suppress("UNCHECKED_CAST")
        val field = DriveOffsetRepository::class.java.getDeclaredField("_offsets").apply {
            isAccessible = true
        }
        field.set(
            repository,
            MutableStateFlow(
                listOf(
                    DriveOffset("Generic Drive", "GENERIC", "CDROM", null, 0, 0)
                )
            )
        )

        val found = repository.findOffset("GENERIC", "CDROM")
        assertNotNull(found)
        assertNull(found?.offset)
    }
}
