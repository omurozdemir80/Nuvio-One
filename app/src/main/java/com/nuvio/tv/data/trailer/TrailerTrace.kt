package com.nuvio.tv.data.trailer

import android.util.Log

/**
 * Trailer start-up tracing. Each YouTube request for a trailer logs one line under [TAG] with the
 * code path that asked for it, so a debug report shows which path (in-app, backend or OneTube) ran.
 */
internal object TrailerTrace {
    const val TAG = "TrailerTrace"

    /** The calling methods, nearest first, without the trace helpers themselves. */
    fun caller(depth: Int = 5): String = Throwable().stackTrace.asSequence()
        .map { it.className.substringAfterLast('.') + "." + it.methodName }
        .filterNot { it.startsWith("TrailerTrace") || it.startsWith("Throwable") }
        .drop(1)
        .take(depth)
        .joinToString(" < ")

    fun log(message: String) {
        Log.i(TAG, message)
    }
}
