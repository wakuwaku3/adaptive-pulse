package io.github.wakuwaku3.adaptivepulse.mobile.diagnostics

import java.nio.file.Files
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticFilesTest {
    @Test fun retainsOneMonthAndExportsInDateOrder() {
        val root = Files.createTempDirectory("sync-logs").toFile()
        try {
            val store = DiagnosticFiles(root.resolve("logs"))
            val today = LocalDate.parse("2026-12-08")
            store.append(today.minusDays(33), "old\n")
            store.append(today.minusDays(30), "month\n")
            store.append(today, "today\n")
            assertFalse(root.resolve("logs/${today.minusDays(33)}.log").exists())
            assertTrue(root.resolve("logs/${today.minusDays(30)}.log").exists())
            assertEquals("month\ntoday\n", store.export(root.resolve("share/log.txt")).readText())
        } finally {
            root.deleteRecursively()
        }
    }
}
