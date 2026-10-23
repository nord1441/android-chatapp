package uk.nordtek.characterchat.llm

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okio.BufferedSource
import java.io.IOException

/**
 * Provider-independent HTTP plumbing shared by the [LlmClient] implementations.
 *
 * Runs the call produced by [newRequest] (invoked lazily, on collection) on the IO dispatcher and hands the
 * response body to [readBody], which emits events through the supplied `send`.
 * - A non-2xx response becomes [LlmErrors.fromResponse]; an [IOException] (before or during the body) becomes
 *   [LlmErrors.network], unless the call was cancelled, in which case it is a [CancellationException].
 * - The response is always closed; cancelling the collector cancels the OkHttp call and the reader is joined,
 *   so no thread or connection outlives the flow.
 * - Exceptions thrown by [readBody] other than [IOException] (e.g. [LlmException]) propagate unchanged.
 */
internal fun streamCall(
    http: OkHttpClient,
    newRequest: () -> Request,
    readBody: suspend (BufferedSource, suspend (LlmEvent) -> Unit) -> Unit,
): Flow<LlmEvent> = channelFlow {
    val call = http.newCall(newRequest())
    val reader = launch(Dispatchers.IO) {
        try {
            call.execute().use { response ->
                if (!response.isSuccessful) throw LlmErrors.fromResponse(response)
                val src = response.body?.source() ?: throw LlmException(LlmErrorKind.OTHER, "空のレスポンス")
                readBody(src) { send(it) }
            }
        } catch (_: SseLimitExceededException) {
            throw LlmException(LlmErrorKind.OTHER, "応答が大きすぎます")
        } catch (e: IOException) {
            if (call.isCanceled()) throw CancellationException("cancelled")
            throw LlmErrors.network(e)
        }
    }
    try { reader.join() } finally { call.cancel() } // collector cancellation cancels the call
}

/**
 * Executes [request] and returns the body text of a 2xx response, or null on any non-2xx status or I/O failure.
 * Cancelling the calling coroutine cancels the OkHttp call. Never throws except for coroutine cancellation.
 */
internal suspend fun OkHttpClient.fetchText(request: Request): String? {
    val call = newCall(request)
    return suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { cont.resumeWith(Result.success(null)) }
            override fun onResponse(call: Call, response: Response) {
                val result = response.use { r ->
                    try { if (r.isSuccessful) r.body?.string() else null } catch (_: IOException) { null }
                }
                cont.resumeWith(Result.success(result))
            }
        })
    }
}

/**
 * Like [fetchText] but failures are reported: a non-2xx status becomes [LlmErrors.fromResponse] and an I/O failure
 * [LlmErrors.network] (neither contains request headers). Cancellation cancels the OkHttp call.
 */
internal suspend fun OkHttpClient.fetchTextOrThrow(request: Request): String {
    val call = newCall(request)
    return suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { cont.resumeWith(Result.failure(LlmErrors.network(e))) }
            override fun onResponse(call: Call, response: Response) {
                val result: Result<String> = response.use { r ->
                    if (!r.isSuccessful) Result.failure(LlmErrors.fromResponse(r))
                    else try { Result.success(r.body?.string().orEmpty()) } catch (e: IOException) { Result.failure(LlmErrors.network(e)) }
                }
                cont.resumeWith(result)
            }
        })
    }
}

internal fun modelListUnreadable(cause: Throwable) = LlmException(LlmErrorKind.OTHER, "モデル一覧を読み取れませんでした", cause)
