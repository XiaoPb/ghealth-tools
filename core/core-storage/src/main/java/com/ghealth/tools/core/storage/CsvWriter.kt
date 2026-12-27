package com.ghealth.tools.core.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream

class CsvWriter(
    private val file: File,
    private val rule: CsvRule,
    private val infoJson: String = ""
) {
    var outputFile: File = file
        private set
    private var writer: BufferedWriter? = null
    private var rowCount = 0
    private var lastFlush = 0L

    suspend fun open() = withContext(Dispatchers.IO) {
        check(writer == null)
        file.parentFile?.mkdirs()
        var candidate = file
        var suffix = 0
        while ((candidate.name.startsWith("extra_") &&
                File(candidate.parent, candidate.name.replaceFirst("extra_", "uploaded_")).exists()) ||
            !candidate.createNewFile()
        ) {
            candidate = File(file.parentFile, "${file.nameWithoutExtension}_${++suffix}.${file.extension}")
        }
        outputFile = candidate
        val stream = FileOutputStream(candidate).bufferedWriter(Charsets.UTF_8)
        try {
            if (infoJson.isNotEmpty()) {
                stream.write(infoJson.replace(Regex("\\r\\n?|\\n"), Regex.escapeReplacement("\\n")))
                stream.newLine()
            }
            stream.write(rule.columns.joinToString(rule.delimiter))
            stream.newLine()
            rowCount = 0
            lastFlush = System.nanoTime()
            writer = stream
        } catch (e: Exception) {
            stream.close()
            throw e
        }
    }

    suspend fun writeRow(values: Map<String, Any?>) =
        writeRawRow(rule.columns.map { values[it] })

    suspend fun writeRawRow(values: List<Any?>) = withContext(Dispatchers.IO) {
        val stream = checkNotNull(writer) { "CSV is closed" }
        stream.write(values.joinToString(rule.delimiter) { it?.toString().orEmpty() })
        stream.newLine()
        val now = System.nanoTime()
        if (++rowCount % 100 == 0 || now - lastFlush >= 1_000_000_000L) {
            stream.flush()
            lastFlush = now
        }
    }

    suspend fun flush() = withContext(Dispatchers.IO) {
        writer?.flush()
    }

    suspend fun close() = withContext(Dispatchers.IO) {
        val stream = writer
        writer = null
        stream?.close()
        Timber.d("CsvWriter closed: ${outputFile.absolutePath}, rows=$rowCount")
    }

    val isOpen: Boolean get() = writer != null
}
