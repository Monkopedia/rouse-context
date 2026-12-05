package com.rousecontext.app.cert

import android.content.Context
import android.util.Log
import com.rousecontext.tunnel.CtKeyFact
import com.rousecontext.tunnel.CtKeyFactCache
import java.io.File
import java.io.IOException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Durable [CtKeyFactCache] in `filesDir` (issue #754).
 *
 * One line per crt.sh id: `<id> <spki sha256 hex> <earliest SCT epoch ms | ->`, oldest
 * first, bounded by [CtKeyFactCache.MAX_ENTRIES]. Public CT data only: no key or
 * certificate material. The security check usually runs in a fresh WorkManager process,
 * so an in-memory cache would re-download every certificate on every run.
 *
 * Failures never break the check: an unreadable file reads as empty and a failed write
 * is logged, costing at most a repeat download.
 */
class FileCtKeyFactCache(private val context: Context) : CtKeyFactCache {

    private val file get() = File(context.filesDir, FILE_NAME)
    private val lock = Mutex()

    override suspend fun get(crtShId: Long): CtKeyFact? = lock.withLock { read()[crtShId] }

    override suspend fun put(crtShId: Long, fact: CtKeyFact) {
        lock.withLock {
            val facts = read()
            facts.remove(crtShId)
            facts[crtShId] = fact
            while (facts.size > CtKeyFactCache.MAX_ENTRIES) {
                facts.remove(facts.keys.first())
            }
            write(facts)
        }
    }

    private fun read(): LinkedHashMap<Long, CtKeyFact> {
        val facts = LinkedHashMap<Long, CtKeyFact>()
        val lines = try {
            if (file.exists()) file.readLines() else emptyList()
        } catch (e: IOException) {
            Log.w(TAG, "Unreadable CT key-fact cache; treating as empty", e)
            emptyList()
        }
        for (line in lines) {
            parseLine(line)?.let { (id, fact) -> facts[id] = fact }
        }
        return facts
    }

    private fun parseLine(line: String): Pair<Long, CtKeyFact>? {
        val parts = line.trim().split(' ')
        if (parts.size != FIELD_COUNT || !SPKI_HEX.matches(parts[1])) return null
        val id = parts[0].toLongOrNull() ?: return null
        val time = if (parts[2] == NO_TIME) null else parts[2].toLongOrNull() ?: return null
        return id to CtKeyFact(parts[1], time)
    }

    private fun write(facts: Map<Long, CtKeyFact>) {
        val text = facts.entries.joinToString("") { (id, fact) ->
            "$id ${fact.spkiSha256} ${fact.loggedAtEpochMs ?: NO_TIME}\n"
        }
        try {
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        } catch (e: IOException) {
            Log.w(TAG, "Failed to persist CT key-fact cache", e)
        }
    }

    private companion object {
        const val TAG = "FileCtKeyFactCache"
        const val FILE_NAME = "rouse_ct_key_facts.txt"
        const val NO_TIME = "-"
        const val FIELD_COUNT = 3
        val SPKI_HEX = Regex("[0-9a-f]{64}")
    }
}
