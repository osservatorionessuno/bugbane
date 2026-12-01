package org.osservatorionessuno.bugbane.screens

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class ResultsReportTest {
    @Test
    fun rendersOneBlockPerResult() {
        val results = listOf(
            GroupedScanResult("a", "critical", "Known spyware", "matched domain", listOf(
                DetectionEntry(listOf("evil.example", "2024-01-01")),
                DetectionEntry(emptyList()),
                DetectionEntry(listOf("bad.example")),
            )),
            GroupedScanResult("b", "info", "Sideloaded app", "", listOf(DetectionEntry(listOf("com.x")))),
        )
        assertEquals(
            """
            CRITICAL: Known spyware (3)
              matched domain
              - evil.example, 2024-01-01
              - bad.example

            INFO: Sideloaded app
              - com.x
            """.trimIndent(),
            resultsReport(results),
        )
    }

    @Test
    fun emptyIsExplicit() = assertEquals("No detections", resultsReport(emptyList()))
}
