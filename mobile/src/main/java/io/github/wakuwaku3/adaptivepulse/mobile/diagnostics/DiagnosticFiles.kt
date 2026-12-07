package io.github.wakuwaku3.adaptivepulse.mobile.diagnostics

import java.io.File
import java.time.LocalDate

internal class DiagnosticFiles(private val directory: File) {
    fun append(today: LocalDate, line: String) {
        check(directory.isDirectory || directory.mkdirs())
        File(directory, "$today.log").appendText(line)
        directory.listFiles()?.forEach { file ->
            val day = runCatching { LocalDate.parse(file.name.removeSuffix(".log")) }.getOrNull()
            if (file.extension == "log" && day != null && day.isBefore(today.minusDays(32))) file.delete()
        }
    }

    fun export(target: File): File {
        check(target.parentFile?.let { it.isDirectory || it.mkdirs() } == true)
        target.bufferedWriter().use { out ->
            directory.listFiles()?.filter { it.extension == "log" }?.sortedBy { it.name }?.forEach { file ->
                file.bufferedReader().use { input -> input.copyTo(out) }
            }
        }
        return target
    }
}
