package no.nav.helse.flex.sykepengesoknad

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.LocalDate

class ToInstantAtStartOfDayOsloTidExtensionTest {
    @Test
    fun `Dato i sommertid blir konvertert til midnatt norsk tid`() {
        LocalDate.of(2025, 5, 10).toInstantAtStartOfDayOsloTid().toString() shouldBe "2025-05-09T22:00:00Z"
    }

    @Test
    fun `Dato i vintertid blir konvertert til midnatt norsk tid`() {
        LocalDate.of(2025, 1, 10).toInstantAtStartOfDayOsloTid().toString() shouldBe "2025-01-09T23:00:00Z"
    }
}
