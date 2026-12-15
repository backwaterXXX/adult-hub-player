package com.adulthub.tv.data.api

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Test

class LibraryDiscoveryIntegrationTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `toTvItem maps reasons and uses neutral fact-based title fallback when blank`() {
        val dto = CatalogVideoItemDto(
            id = "telegram:-1001:1:2",
            title = "   ",
            durationSeconds = 2520,
            reasons = listOf("Ten sam wykonawca", "To samo studio")
        )
        val item = dto.toTvItem("https://hub.example")
        assertEquals("Video · 42m", item.title)
        assertEquals(listOf("Ten sam wykonawca", "To samo studio"), item.reasons)

        val shortDto = CatalogVideoItemDto(id = "v2", title = "", durationSeconds = 30)
        assertEquals("Library Video", shortDto.toTvItem().title)
    }

    @Test
    fun `discover response dto decodes sections, seed, and item reasons`() {
        val raw = """
            {
              "seed": "2026121520-abc",
              "sections": [
                {
                  "id": "discover_new",
                  "title": "Odkryj coś nowego",
                  "kind": "discover_new",
                  "items": [
                    {
                      "id": "v1",
                      "title": "Scene One",
                      "duration_seconds": 900,
                      "reasons": ["Ten sam wykonawca"]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()
        val parsed = json.decodeFromString<CatalogDiscoverResponseDto>(raw)
        assertEquals("2026121520-abc", parsed.seed)
        assertEquals(1, parsed.sections.size)
        assertEquals("discover_new", parsed.sections[0].id)
        assertEquals(listOf("Ten sam wykonawca"), parsed.sections[0].items[0].reasons)
    }
}
