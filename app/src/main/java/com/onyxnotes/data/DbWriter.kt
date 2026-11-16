package com.onyxnotes.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A single, app-lifetime serial queue for all database work. Being app-scoped (not tied to an
 * Activity) means a stroke written just before the screen closes is still saved, and being serial
 * guarantees writes happen in order (e.g. "add stroke" always lands before its "undo").
 */
@OptIn(ExperimentalCoroutinesApi::class)
object DbWriter {
    val dispatcher = Dispatchers.IO.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    fun write(block: () -> Unit) {
        scope.launch {
            try { block() } catch (t: Throwable) { android.util.Log.e("OnyxNotes", "DB write failed", t) }
        }
    }

    suspend fun <T> read(block: () -> T): T = withContext(dispatcher) { block() }
}
