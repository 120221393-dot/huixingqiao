package com.gggateway.gateway

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Response
import kotlin.coroutines.EmptyCoroutineContext

/**
 * Dedicated elastic view over [Dispatchers.IO] reserved for socket cancellation, response close,
 * connection-pool eviction, and gateway/tunnel shutdown.
 *
 * Because `Dispatchers.IO.limitedParallelism(...)` has its own independent thread quota that is
 * NOT bounded by `Dispatchers.IO`'s default 64-thread limit, cancellation and shutdown can never
 * starve behind blocking upstream response reads occupying `Dispatchers.IO`.
 */
internal val cleanupDispatcher: CoroutineDispatcher = Dispatchers.IO.limitedParallelism(4, "gg-cleanup")

/**
 * Offloads OkHttp socket close / cancel calls to [cleanupDispatcher].
 *
 * Closing an active or pooled TLS socket triggers `SSL_shutdown` writes on the calling thread,
 * which throws `android.os.NetworkOnMainThreadException` when invoked from the Android main thread
 * (including inside `CancellableContinuation.invokeOnCancellation` when cancelled from Main).
 */
internal fun cancelCallOffMain(call: Call) {
    cleanupDispatcher.dispatch(EmptyCoroutineContext, Runnable {
        runCatching { call.cancel() }
    })
}

internal fun cancelCallsOffMain(calls: List<Call>) {
    if (calls.isEmpty()) return
    cleanupDispatcher.dispatch(EmptyCoroutineContext, Runnable {
        calls.forEach { runCatching { it.cancel() } }
    })
}

internal fun closeResponseOffMain(response: Response) {
    cleanupDispatcher.dispatch(EmptyCoroutineContext, Runnable {
        runCatching { response.close() }
    })
}

/**
 * Runs [block] while watching the calling coroutine: when it is cancelled (for example because the
 * local client disconnected), the OkHttp [call] is cancelled too so a blocking body read unblocks
 * immediately instead of lingering until the next upstream byte or the idle timeout fires.
 */
internal suspend fun <T> withCallCancellation(call: Call, block: suspend () -> T): T = coroutineScope {
    val watcher = launch(cleanupDispatcher, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            runCatching { call.cancel() }
        }
    }
    try {
        block()
    } finally {
        watcher.cancel()
    }
}
