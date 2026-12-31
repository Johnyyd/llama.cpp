package com.example.llama

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * Sends state and conversation events from the Master to each connected Worker.
 * Events are queued per Worker so prompt/answer ordering is preserved.
 */
class WorkerNotifier(private val scope: CoroutineScope) {

    private val lock = Any()
    private val channels = ConcurrentHashMap<String, Channel<JSONObject>>()
    private val jobs = ConcurrentHashMap<String, Job>()

    fun setTargets(urls: List<String>) {
        synchronized(lock) {
            val desired = urls.filter { it.isNotBlank() }.distinct().toSet()
            val iterator = channels.keys.iterator()
            while (iterator.hasNext()) {
                val url = iterator.next()
                if (url !in desired) {
                    channels.remove(url)?.close()
                    jobs.remove(url)?.cancel()
                }
            }
            for (url in desired) {
                if (channels.containsKey(url)) continue
                val channel = Channel<JSONObject>(Channel.UNLIMITED)
                channels[url] = channel
                jobs[url] = scope.launch(Dispatchers.IO) {
                    for (event in channel) {
                        post(url, event)
                    }
                }
            }
        }
    }

    fun emit(type: String, configure: JSONObject.() -> Unit = {}) {
        val event = JSONObject().put("type", type).apply(configure)
        synchronized(lock) {
            for (channel in channels.values) {
                channel.trySend(event)
            }
        }
    }

    private fun post(url: String, event: JSONObject) {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 2000
                readTimeout = 2500
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Connection", "keep-alive")
            }
            connection.outputStream.use { it.write(event.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code in 200..299) {
                connection.inputStream?.bufferedReader()?.use { it.readText() }
            } else {
                connection.errorStream?.bufferedReader()?.use { it.readText() }
                Log.w(TAG, "Worker event to $url failed: HTTP $code")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to send worker event to $url: ${e.message}")
        } finally {
            connection?.disconnect()
        }
    }

    companion object {
        private const val TAG = "WorkerNotifier"
    }
}
