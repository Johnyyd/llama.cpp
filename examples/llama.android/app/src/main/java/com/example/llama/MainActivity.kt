package com.example.llama

import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import com.arm.aichat.gguf.GgufMetadata
import com.arm.aichat.gguf.GgufMetadataReader
import com.arm.aichat.isModelLoaded
import com.google.android.material.button.MaterialButton
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.materialswitch.MaterialSwitch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class MainActivity : AppCompatActivity() {

    // Android views
    private lateinit var ggufTv: TextView
    private lateinit var messagesRv: RecyclerView
    private lateinit var userInputEt: EditText
    private lateinit var userActionFab: FloatingActionButton
    private lateinit var loadModelBtn: MaterialButton
    private lateinit var clearContextBtn: MaterialButton
    private lateinit var workerModeSwitch: MaterialSwitch
    private lateinit var rpcServersContainer: LinearLayout
    private lateinit var addRpcServerBtn: MaterialButton
    private lateinit var rpcStatusTv: TextView
    private lateinit var workerLogTv: TextView
    private lateinit var tokenLogTv: TextView
    private val rpcServerRows = mutableListOf<View>()

    // Arm AI Chat inference engine
    @Volatile
    private var engine: InferenceEngine? = null
    private var generationJob: Job? = null
    private var httpServer: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private val inferenceMutex = Mutex()
    private var lastProcessedMessageCount = 0
    private var modelMetadataSummary: String = ""
    private var totalGeneratedTokens = 0
    private var turnCounter = 0

    // Conversation states
    private var isModelReady = false
    private var isBusy = false
    private var isGenerating = false
    @Volatile
    private var isWorkerMode = false
    @Volatile
    private var rpcServerRunning = false
    @Volatile
    private var qntCliServerStarting = false
    @Volatile
    private var workerStatusServer: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private val workerNotifier by lazy { WorkerNotifier(lifecycleScope) }
    private val messages = mutableListOf<Message>()
    private val lastAssistantMsg = StringBuilder()
    private val messageAdapter = MessageAdapter(messages)
    private val workerLogLines = mutableListOf<String>()
    private val workerLogTimeFormat = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var rpcClientMonitorJob: Job? = null
    private var lastRpcClients: List<String> = emptyList()
    private var pendingRpcClients: List<String> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        // View model boilerplate and state management is out of this basic sample's scope
        onBackPressedDispatcher.addCallback { Log.w(TAG, "Ignore back press for simplicity") }

        // Find views
        ggufTv = findViewById(R.id.gguf)
        messagesRv = findViewById(R.id.messages)
        messagesRv.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        messagesRv.adapter = messageAdapter
        userInputEt = findViewById(R.id.user_input)
        userActionFab = findViewById(R.id.fab)
        loadModelBtn = findViewById(R.id.load_model_btn)
        clearContextBtn = findViewById(R.id.clear_context_btn)
        workerModeSwitch = findViewById(R.id.worker_mode_switch)
        rpcServersContainer = findViewById(R.id.rpc_servers_container)
        addRpcServerBtn = findViewById(R.id.add_rpc_server_btn)
        rpcStatusTv = findViewById(R.id.rpc_status_tv)
        workerLogTv = findViewById(R.id.worker_log_tv)
        tokenLogTv = findViewById(R.id.token_log_tv)
        addRpcServerRow()
        addRpcServerBtn.setOnClickListener {
            addRpcServerRow()
        }

        updateUiControls()
        workerModeSwitch.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked != isWorkerMode) {
                setWorkerMode(isChecked)
            }
        }

        // Arm AI Chat initialization
        lifecycleScope.launch(Dispatchers.Default) {
            getEngine()
        }

        // Start HTTP server for qnt-cli integration
        startQntCliServer()
        // Receive status and conversation updates from a connected Master
        startWorkerStatusServer()

        // Upon CTA button tapped
        userActionFab.setOnClickListener {
            if (isModelReady) {
                // If model is ready, validate input and send to engine
                handleUserInput()
            } else {
                // Otherwise, prompt user to select a GGUF metadata on the device
                getContent.launch(arrayOf("*/*"))
            }
        }

        loadModelBtn.setOnClickListener {
            getContent.launch(arrayOf("*/*"))
        }

        clearContextBtn.setOnClickListener {
            clearContextAndCache()
        }
    }

    private suspend fun getEngine(): InferenceEngine =
        engine ?: withContext(Dispatchers.Default) {
            AiChat.getInferenceEngine(applicationContext).also { engine = it }
        }

    private fun addRpcServerRow(endpoint: String = "") {
        val row = layoutInflater.inflate(R.layout.item_rpc_server, rpcServersContainer, false)
        val endpointEt = row.findViewById<EditText>(R.id.rpc_server_row_et)
        val removeBtn = row.findViewById<MaterialButton>(R.id.remove_rpc_server_btn)
        endpointEt.setText(endpoint)
        removeBtn.setOnClickListener {
            if (rpcServerRows.size > 1) {
                rpcServersContainer.removeView(row)
                rpcServerRows.remove(row)
            } else {
                endpointEt.setText("")
            }
            updateUiControls()
        }
        rpcServerRows.add(row)
        rpcServersContainer.addView(row)
        updateUiControls()
    }

    private fun normalizeEndpoint(raw: String): String {
        val endpoint = raw.trim()
        if (endpoint.isEmpty()) return ""
        return if (endpoint.contains(':')) endpoint else "$endpoint:8090"
    }

    private fun parseRpcEndpoints(input: String): List<String> =
        input.split(',')
            .map { normalizeEndpoint(it) }
            .filter { it.isNotEmpty() }
            .distinct()

    private fun getRpcServersInput(): String =
        parseRpcEndpoints(
            rpcServerRows.joinToString(",") { row ->
                row.findViewById<EditText>(R.id.rpc_server_row_et).text.toString()
            }
        ).joinToString(",")

    private fun workerStatusUrls(endpoints: List<String>): List<String> =
        endpoints.mapNotNull { endpoint ->
            val host = endpoint.substringBeforeLast(':', "").trim()
            if (host.isEmpty()) null else "http://$host:$WORKER_STATUS_PORT/worker/event"
        }.distinct()

    private fun updateUiControls() {
        loadModelBtn.isEnabled = !isBusy && !isWorkerMode
        clearContextBtn.isEnabled = isModelReady && !isBusy && !isGenerating && !isWorkerMode
        userInputEt.isEnabled = isModelReady && !isBusy && !isGenerating && !isWorkerMode
        userActionFab.isEnabled = !isBusy && !isGenerating && !isWorkerMode
        workerModeSwitch.isEnabled = !isBusy
        val rpcInputEditable = !isBusy && !isWorkerMode
        addRpcServerBtn.isEnabled = rpcInputEditable
        for (row in rpcServerRows) {
            row.findViewById<EditText>(R.id.rpc_server_row_et).isEnabled = rpcInputEditable
            row.findViewById<MaterialButton>(R.id.remove_rpc_server_btn).isEnabled = rpcInputEditable
        }
        userActionFab.setImageResource(
            if (isModelReady) R.drawable.outline_send_24 else R.drawable.outline_folder_open_24
        )
    }

    private fun updateInputHint() {
        userInputEt.hint = if (isModelReady) {
            "Type and send a message!"
        } else {
            "Please first pick a GGUF model file to import."
        }
    }

    private fun resetConversationState() {
        messages.clear()
        lastAssistantMsg.clear()
        messageAdapter.notifyDataSetChanged()
        lastProcessedMessageCount = 0
        totalGeneratedTokens = 0
        turnCounter = 0
    }

    private fun clearContextAndCache() {
        if (!isModelReady || isBusy) return

        isBusy = true
        updateUiControls()

        lifecycleScope.launch {
            try {
                generationJob?.cancel()
                generationJob?.join()
                generationJob = null
                isGenerating = false

                withContext(Dispatchers.IO) {
                    inferenceMutex.withLock {
                        getEngine().clearContext()
                    }
                }

                withContext(Dispatchers.Main) {
                    resetConversationState()
                    ggufTv.text = modelMetadataSummary
                    updateInputHint()
                    isBusy = false
                    updateUiControls()
                    Toast.makeText(this@MainActivity, "Context and cache cleared", Toast.LENGTH_SHORT).show()
                }
                workerNotifier.emit("clear")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to clear context", e)
                withContext(Dispatchers.Main) {
                    isBusy = false
                    updateUiControls()
                    Toast.makeText(
                        this@MainActivity,
                        "Failed to clear context: ${e.message ?: "unknown error"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    private fun setWorkerMode(worker: Boolean) {
        isWorkerMode = worker
        if (!worker) {
            rpcClientMonitorJob?.cancel()
            rpcClientMonitorJob = null
            lastRpcClients = emptyList()
            pendingRpcClients = emptyList()
            workerLogTv.visibility = View.GONE
            rpcServersContainer.visibility = View.VISIBLE
            addRpcServerBtn.visibility = View.VISIBLE
            rpcStatusTv.text = if (rpcServerRunning) {
                "Master mode: RPC worker still running on :8090 (restart app to stop it)"
            } else {
                "Master mode: local model or connect to Worker RPC"
            }
            if (!rpcServerRunning && httpServer == null) {
                startQntCliServer()
            }
            updateUiControls()
            return
        }

        workerLogLines.clear()
        workerLogTv.text = ""
        workerLogTv.visibility = View.VISIBLE
        rpcServersContainer.visibility = View.GONE
        addRpcServerBtn.visibility = View.GONE
        rpcStatusTv.text = "Starting RPC server on 0.0.0.0:8090..."
        appendWorkerLog("Starting Worker mode on 0.0.0.0:8090")
        isBusy = true
        updateUiControls()

        lifecycleScope.launch {
            try {
                // Wait for any in-flight Ktor start, then free port 8090 before starting the RPC server.
                while (qntCliServerStarting) {
                    delay(20)
                }
                withContext(Dispatchers.IO) {
                    httpServer?.stop(100, 100)
                    httpServer = null
                }

                generationJob?.cancel()
                generationJob?.join()
                generationJob = null
                isGenerating = false

                val e = getEngine()
                withContext(Dispatchers.IO) {
                    e.state.first {
                        it !is InferenceEngine.State.Uninitialized &&
                            it !is InferenceEngine.State.Initializing
                    }
                    inferenceMutex.withLock {
                        val state = e.state.value
                        if (state.isModelLoaded || state is InferenceEngine.State.Error) {
                            e.cleanUp()
                        }
                    }
                }

                withContext(Dispatchers.Main) {
                    isModelReady = false
                    resetConversationState()
                    updateInputHint()
                }

                val started = withContext(Dispatchers.IO) {
                    e.startRpcServer(InferenceEngine.DEFAULT_RPC_ENDPOINT)
                }
                rpcServerRunning = started

                withContext(Dispatchers.Main) {
                    isBusy = false
                    if (started) {
                        rpcStatusTv.text =
                            "Worker RPC listening on 0.0.0.0:8090\nWaiting for Master to load model (status port $WORKER_STATUS_PORT)"
                        appendWorkerLog("Worker RPC listening on 0.0.0.0:8090")
                        appendWorkerLog("Worker status HTTP listening on 0.0.0.0:$WORKER_STATUS_PORT")
                        startRpcClientMonitor()
                    } else {
                        rpcStatusTv.text = "Failed to start RPC server on 0.0.0.0:8090"
                        appendWorkerLog("Failed to start RPC server on 0.0.0.0:8090")
                        isWorkerMode = false
                        workerModeSwitch.isChecked = false
                        rpcServersContainer.visibility = View.VISIBLE
                        addRpcServerBtn.visibility = View.VISIBLE
                        if (httpServer == null) {
                            startQntCliServer()
                        }
                        Toast.makeText(this@MainActivity, "Failed to start RPC server", Toast.LENGTH_LONG).show()
                    }
                    updateUiControls()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to enter worker mode", e)
                rpcClientMonitorJob?.cancel()
                rpcClientMonitorJob = null
                withContext(Dispatchers.Main) {
                    isBusy = false
                    isWorkerMode = false
                    workerModeSwitch.isChecked = false
                    rpcServersContainer.visibility = View.VISIBLE
                    addRpcServerBtn.visibility = View.VISIBLE
                    rpcStatusTv.text = "Failed to start RPC server: ${e.message ?: "unknown error"}"
                    appendWorkerLog("Failed to start RPC server: ${e.message ?: "unknown error"}")
                    if (httpServer == null) {
                        startQntCliServer()
                    }
                    updateUiControls()
                }
            }
        }
    }

    /**
     * HTTP server on the Worker that receives model/status/conversation events from the Master.
     */
    private fun startWorkerStatusServer() {
        if (workerStatusServer != null) return
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val server = embeddedServer(CIO, port = WORKER_STATUS_PORT, host = "0.0.0.0") {
                    routing {
                        post("/worker/event") {
                            try {
                                val event = JSONObject(call.receiveText())
                                withContext(Dispatchers.Main) {
                                    handleWorkerEvent(event)
                                }
                                call.respondText("ok", ContentType.Text.Plain)
                            } catch (e: Exception) {
                                Log.e(TAG, "Invalid worker event", e)
                                call.respondText("bad request", ContentType.Text.Plain, HttpStatusCode.BadRequest)
                            }
                        }
                    }
                }
                workerStatusServer = server
                server.start(wait = false)
                Log.i(TAG, "Worker status HTTP server listening on port $WORKER_STATUS_PORT")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start worker status HTTP server", e)
            }
        }
    }

    private fun appendWorkerLog(message: String) {
        Log.i(TAG, "Worker log: $message")
        runOnUiThread {
            val ts = workerLogTimeFormat.format(Date())
            workerLogLines.add("[$ts] $message")
            while (workerLogLines.size > WORKER_LOG_MAX_LINES) {
                workerLogLines.removeAt(0)
            }
            workerLogTv.text = workerLogLines.joinToString("\n")
        }
    }

    private fun startRpcClientMonitor() {
        rpcClientMonitorJob?.cancel()
        lastRpcClients = emptyList()
        pendingRpcClients = emptyList()
        rpcClientMonitorJob = lifecycleScope.launch {
            while (isActive && isWorkerMode) {
                val clients = withContext(Dispatchers.IO) {
                    runCatching { getEngine().getActiveRpcClients() }
                        .onFailure { Log.w(TAG, "Failed to poll active RPC clients", it) }
                        .getOrDefault(emptyList())
                        .distinct()
                        .sorted()
                }
                if (clients == pendingRpcClients) {
                    if (clients != lastRpcClients) {
                        val added = clients.filterNot { it in lastRpcClients }
                        val removed = lastRpcClients.filterNot { it in clients }
                        if (added.isNotEmpty()) {
                            appendWorkerLog("Master RPC connected: ${added.joinToString()}")
                        }
                        if (removed.isNotEmpty()) {
                            appendWorkerLog("Master RPC disconnected: ${removed.joinToString()}")
                        }
                        lastRpcClients = clients
                    }
                } else {
                    pendingRpcClients = clients
                }
                delay(RPC_CLIENT_POLL_MS)
            }
        }
    }

    private fun handleWorkerEvent(event: JSONObject) {
        if (!isWorkerMode) return
        when (event.optString("type")) {
            "model_loading" -> {
                val model = event.optString("model")
                appendWorkerLog(
                    if (model.isNotBlank()) "Master status: loading model ($model)"
                    else "Master status: loading model"
                )
                rpcStatusTv.text = if (model.isNotBlank()) {
                    "Worker: server is loading model ($model)..."
                } else {
                    "Worker: server is loading model..."
                }
            }
            "model_loaded" -> {
                val model = event.optString("model")
                val message = event.optString("message")
                appendWorkerLog(
                    if (model.isNotBlank()) "Master status: model loaded ($model)"
                    else "Master status: model loaded"
                )
                if (message.isNotBlank()) {
                    appendWorkerLog("Hardware usage: $message")
                }
                resetConversationState()
                rpcStatusTv.text = buildString {
                    append(
                        if (model.isNotBlank()) "Worker: server loaded model successfully ($model)"
                        else "Worker: server loaded model successfully"
                    )
                    if (message.isNotBlank()) {
                        append("\n$message")
                    }
                }
                Toast.makeText(this, "Server loaded model successfully", Toast.LENGTH_LONG).show()
            }
            "model_error" -> {
                val message = event.optString("message")
                appendWorkerLog("Master status: model error: $message")
                rpcStatusTv.text = "Worker: server failed to load model: $message"
                Toast.makeText(this, "Server failed to load model", Toast.LENGTH_LONG).show()
            }
            "prompt" -> {
                val text = event.optString("text")
                if (text.isEmpty()) return
                appendWorkerLog("Master prompt received (${text.length} chars)")
                val startIdx = messages.size
                messages.add(Message(UUID.randomUUID().toString(), text, true))
                lastAssistantMsg.clear()
                messageAdapter.notifyItemRangeInserted(startIdx, 1)
                messagesRv.scrollToPosition(messages.size - 1)
                rpcStatusTv.text = "Worker: server received prompt, generating answer..."
            }
            "answer" -> {
                val text = event.optString("text")
                if (text.isEmpty()) return
                appendWorkerLog("Master answer received (${text.length} chars)")
                val index = messages.size
                messages.add(Message(UUID.randomUUID().toString(), text, false))
                messageAdapter.notifyItemInserted(index)
                messagesRv.scrollToPosition(messages.size - 1)
                rpcStatusTv.text = "Worker: server idle - model loaded"
            }
            "clear" -> {
                appendWorkerLog("Master cleared context")
                resetConversationState()
                rpcStatusTv.text = "Worker: server cleared context - model loaded"
            }
            else -> {
                appendWorkerLog("Master event: ${event.optString("type")}")
            }
        }
    }

    /**
     * Start HTTP server for qnt-cli integration
     * Listens on port 8090 on all interfaces, OpenAI-compatible endpoints
     */
    private fun startQntCliServer() {
        if (httpServer != null || qntCliServerStarting || isWorkerMode) return
        qntCliServerStarting = true
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                if (isWorkerMode) {
                    return@launch
                }
                val server = embeddedServer(CIO, port = 8090, host = "0.0.0.0") {
                    routing {
                        post("/v1/chat/completions") {
                            val body = call.receiveText()
                            if (!isModelReady) {
                                val err = JSONObject().put(
                                    "error",
                                    JSONObject()
                                        .put("message", "No model loaded. Select a GGUF file in the app first.")
                                        .put("type", "invalid_request_error")
                                        .put("code", "model_not_loaded")
                                ).toString()
                                call.respondText(err, ContentType.Application.Json, HttpStatusCode.BadRequest)
                                return@post
                            }

                            try {
                                val req = JSONObject(body)
                                val stream = req.optBoolean("stream", false)
                                val maxTokens = req.optInt("max_tokens", InferenceEngine.DEFAULT_PREDICT_LENGTH)
                                val messagesArr = req.optJSONArray("messages")
                                val prompt = extractIncrementalPrompt(messagesArr)

                                if (stream) {
                                    call.respondTextWriter(contentType = ContentType.Text.EventStream) {
                                        inferenceMutex.withLock {
                                            val turn = ++turnCounter
                                            var turnTokens = 0
                                            val startMs = System.currentTimeMillis()
                                            val preview = if (prompt.length > 300) prompt.take(300) + "..." else prompt
                                            appendUiPrompt("[qnt-cli #$turn] $preview")
                                            workerNotifier.emit("prompt") { put("text", prompt) }
                                            updateTokenStatsUi(turn, 0, 0L, "generating...")
                                            val id = "chatcmpl-${UUID.randomUUID()}"
                                            getEngine().sendUserPrompt(prompt, maxTokens).collect { token ->
                                                turnTokens++
                                                totalGeneratedTokens++
                                                appendUiToken(token)
                                                updateTokenStatsUi(turn, turnTokens, System.currentTimeMillis() - startMs, "generating...")
                                                val chunk = JSONObject()
                                                    .put("id", id)
                                                    .put("object", "chat.completion.chunk")
                                                    .put("model", "gguf-model")
                                                    .put(
                                                        "choices",
                                                        JSONArray().put(
                                                            JSONObject()
                                                                .put("index", 0)
                                                                .put("delta", JSONObject().put("content", token))
                                                        )
                                                    )
                                                write("data: $chunk\n\n")
                                                flush()
                                            }
                                            val elapsedMs = System.currentTimeMillis() - startMs
                                            updateTokenStatsUi(turn, turnTokens, elapsedMs, "done")
                                            val answer = lastAssistantMsg.toString()
                                            if (answer.isNotEmpty()) {
                                                workerNotifier.emit("answer") { put("text", answer) }
                                            }
                                            appendUiToken(formatTokenFooter(turnTokens, elapsedMs))
                                            val doneChunk = JSONObject()
                                                .put("id", id)
                                                .put("object", "chat.completion.chunk")
                                                .put("model", "gguf-model")
                                                .put(
                                                    "choices",
                                                    JSONArray().put(
                                                        JSONObject()
                                                            .put("index", 0)
                                                            .put("delta", JSONObject())
                                                            .put("finish_reason", "stop")
                                                    )
                                                )
                                            write("data: $doneChunk\n\n")
                                            write("data: [DONE]\n\n")
                                            flush()
                                        }
                                    }
                                } else {
                                    val content = inferenceMutex.withLock {
                                        val turn = ++turnCounter
                                        var turnTokens = 0
                                        val startMs = System.currentTimeMillis()
                                        val preview = if (prompt.length > 300) prompt.take(300) + "..." else prompt
                                        appendUiPrompt("[qnt-cli #$turn] $preview")
                                        workerNotifier.emit("prompt") { put("text", prompt) }
                                        updateTokenStatsUi(turn, 0, 0L, "generating...")
                                        val sb = StringBuilder()
                                        getEngine().sendUserPrompt(prompt, maxTokens).collect { token ->
                                            turnTokens++
                                            totalGeneratedTokens++
                                            appendUiToken(token)
                                            updateTokenStatsUi(turn, turnTokens, System.currentTimeMillis() - startMs, "generating...")
                                            sb.append(token)
                                        }
                                        val elapsedMs = System.currentTimeMillis() - startMs
                                        updateTokenStatsUi(turn, turnTokens, elapsedMs, "done")
                                        val answer = sb.toString()
                                        if (answer.isNotEmpty()) {
                                            workerNotifier.emit("answer") { put("text", answer) }
                                        }
                                        appendUiToken(formatTokenFooter(turnTokens, elapsedMs))
                                        sb.toString()
                                    }
                                    val resp = JSONObject()
                                        .put("id", "chatcmpl-${UUID.randomUUID()}")
                                        .put("object", "chat.completion")
                                        .put("model", "gguf-model")
                                        .put(
                                            "choices",
                                            JSONArray().put(
                                                JSONObject()
                                                    .put("index", 0)
                                                    .put(
                                                        "message",
                                                        JSONObject()
                                                            .put("role", "assistant")
                                                            .put("content", content)
                                                    )
                                                    .put("finish_reason", "stop")
                                            )
                                        )
                                        .toString()
                                    call.respondText(resp, ContentType.Application.Json)
                                }
                            } catch (e: Exception) {
                                val err = JSONObject().put(
                                    "error",
                                    JSONObject()
                                        .put("message", e.message ?: "Bad request")
                                        .put("type", "invalid_request_error")
                                        .put("code", 400)
                                ).toString()
                                call.respondText(err, ContentType.Application.Json, HttpStatusCode.BadRequest)
                            }
                        }
                        get("/v1/models") {
                            call.respondText(
                                """{"data":[{"id":"gguf-model","object":"model","owned_by":"user"}]}""",
                                ContentType.Application.Json
                            )
                        }
                    }
                }
                if (isWorkerMode) {
                    return@launch
                }
                httpServer = server
                server.start(wait = false)
                if (isWorkerMode) {
                    server.stop(100, 100)
                    if (httpServer === server) {
                        httpServer = null
                    }
                    return@launch
                }
                Log.i(TAG, "qnt-cli HTTP server started on port 8090")
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start qnt-cli HTTP server", e)
            } finally {
                qntCliServerStarting = false
            }
        }
    }

    private suspend fun updateTokenStatsUi(turn: Int, turnTokens: Int, elapsedMs: Long, status: String) {
        val secs = elapsedMs / 1000.0
        val tokPerSec = if (elapsedMs > 0) turnTokens / secs else 0.0
        val summaryLine = "Tokens: $turnTokens | ${String.format("%.1f", secs)}s | ${String.format("%.2f", tokPerSec)} tok/s (Total: $totalGeneratedTokens, Turn #$turn, $status)"
        val header = buildString {
            append("[LLM Token Log] $status\n")
            append("Turn #$turn: $turnTokens tokens | ${String.format("%.1f", secs)}s | ${String.format("%.2f", tokPerSec)} tok/s\n")
            append("Total session generated: $totalGeneratedTokens tokens")
            if (modelMetadataSummary.isNotEmpty()) {
                append("\n---\n")
                append(modelMetadataSummary)
            }
        }
        withContext(Dispatchers.Main) {
            tokenLogTv.text = summaryLine
            ggufTv.text = header
        }
    }

    private fun formatTokenFooter(turnTokens: Int, elapsedMs: Long): String {
        val secs = elapsedMs / 1000.0
        val tokPerSec = if (elapsedMs > 0) turnTokens / secs else 0.0
        return "\n\n[tokens: $turnTokens | ${String.format("%.1f", secs)}s | ${String.format("%.2f", tokPerSec)} tok/s]"
    }

    private suspend fun appendUiPrompt(promptText: String) {
        withContext(Dispatchers.Main) {
            val startIdx = messages.size
            messages.add(Message(UUID.randomUUID().toString(), promptText, true))
            lastAssistantMsg.clear()
            messages.add(Message(UUID.randomUUID().toString(), "", false))
            messageAdapter.notifyItemRangeInserted(startIdx, 2)
            messagesRv.scrollToPosition(messages.size - 1)
        }
    }

    private suspend fun appendUiToken(token: String) {
        withContext(Dispatchers.Main) {
            val messageCount = messages.size
            if (messageCount > 0 && !messages[messageCount - 1].isUser) {
                messages.removeAt(messageCount - 1).copy(
                    content = lastAssistantMsg.append(token).toString()
                ).let { messages.add(it) }
                messageAdapter.notifyItemChanged(messages.size - 1)
                messagesRv.scrollToPosition(messages.size - 1)
            }
        }
    }

    private fun extractIncrementalPrompt(messages: JSONArray?): String {
        if (messages == null || messages.length() == 0) return ""
        if (messages.length() <= lastProcessedMessageCount) {
            lastProcessedMessageCount = 0
        }
        val parts = mutableListOf<String>()
        for (i in lastProcessedMessageCount until messages.length()) {
            val msg = messages.optJSONObject(i) ?: continue
            val role = msg.optString("role", "user")
            if (role == "assistant") continue
            val content = msg.optString("content", "")
            if (content.isNotEmpty()) {
                if (messages.length() - lastProcessedMessageCount == 1 && role == "user") {
                    lastProcessedMessageCount = messages.length()
                    return content
                }
                parts.add("$role: $content")
            }
        }
        lastProcessedMessageCount = messages.length()
        return parts.joinToString("\n\n")
    }

    private val getContent = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        Log.i(TAG, "Selected file uri:\n $uri")
        uri?.let { handleSelectedModel(it) }
    }

    /**
     * Handles the file Uri from [getContent] result
     */
    private fun handleSelectedModel(uri: Uri) {
        val wasModelReady = isModelReady
        val rpcServers = if (isWorkerMode) "" else getRpcServersInput()
        var replacingModel = false

        // Update UI states
        isBusy = true
        updateUiControls()
        userInputEt.hint = "Parsing GGUF..."
        ggufTv.text = "Parsing metadata from selected file \n$uri"

        lifecycleScope.launch {
            try {
                generationJob?.cancel()
                generationJob?.join()
                generationJob = null
                isGenerating = false

                // Parse GGUF metadata on a background thread
                Log.i(TAG, "Parsing GGUF metadata...")
                val metadata = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use {
                        GgufMetadataReader.create().readStructuredMetadata(it)
                    }
                } ?: throw IOException("Failed to read GGUF metadata")

                // Update UI to show GGUF metadata to user
                Log.i(TAG, "GGUF parsed: \n$metadata")
                modelMetadataSummary = metadata.toString()
                withContext(Dispatchers.Main) {
                    ggufTv.text = modelMetadataSummary
                }

                // Ensure the model file is available
                val modelName = metadata.filename() + FILE_EXTENSION_GGUF
                val modelFile = withContext(Dispatchers.IO) {
                    contentResolver.openInputStream(uri)?.use { input ->
                        ensureModelFile(modelName, input)
                    }
                } ?: throw IOException("Failed to read selected model file")

                replacingModel = true
                withContext(Dispatchers.Main) {
                    isModelReady = false
                    updateUiControls()
                }

                // Unload any previously loaded model before loading the new one
                val inferenceEngine = getEngine()
                withContext(Dispatchers.IO) {
                    inferenceEngine.state.first {
                        it !is InferenceEngine.State.Uninitialized &&
                            it !is InferenceEngine.State.Initializing
                    }
                    inferenceMutex.withLock {
                        val state = inferenceEngine.state.value
                        if (state.isModelLoaded || state is InferenceEngine.State.Error) {
                            inferenceEngine.cleanUp()
                        }
                    }
                }

                workerNotifier.setTargets(workerStatusUrls(parseRpcEndpoints(rpcServers)))

                rpcStatusTv.text = if (rpcServers.isNotEmpty()) {
                    "Master mode: loading model via RPC [$rpcServers]..."
                } else {
                    "Master mode: loading local model..."
                }
                workerNotifier.emit("model_loading") { put("model", modelName) }
                loadModel(modelName, modelFile, rpcServers)

                withContext(Dispatchers.Main) {
                    isModelReady = true
                    resetConversationState()
                    updateInputHint()
                    rpcStatusTv.text = if (rpcServers.isNotEmpty()) {
                        "Master mode: loaded with RPC [$rpcServers]"
                    } else {
                        "Master mode: local model loaded"
                    }
                    isBusy = false
                    updateUiControls()
                }
                workerNotifier.emit("model_loaded") { put("model", modelName) }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to load model from $uri", e)
                workerNotifier.emit("model_error") { put("message", e.message ?: "unknown error") }
                withContext(Dispatchers.Main) {
                    isModelReady = if (replacingModel) false else wasModelReady
                    updateInputHint()
                    if (!isWorkerMode) {
                        rpcStatusTv.text = "Master mode: load failed"
                    }
                    isBusy = false
                    updateUiControls()
                    Toast.makeText(
                        this@MainActivity,
                        "Failed to load model: ${e.message ?: "unknown error"}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    /**
     * Prepare the model file within app's private storage
     */
    private suspend fun ensureModelFile(modelName: String, input: InputStream) =
        withContext(Dispatchers.IO) {
            File(ensureModelsDirectory(), modelName).also { file ->
                // Copy the file into local storage if not yet done
                if (!file.exists()) {
                    Log.i(TAG, "Start copying file to $modelName")
                    withContext(Dispatchers.Main) {
                        userInputEt.hint = "Copying file..."
                    }

                    FileOutputStream(file).use { input.copyTo(it) }
                    Log.i(TAG, "Finished copying file to $modelName")
                } else {
                    Log.i(TAG, "File already exists $modelName")
                }
            }
        }

    /**
     * Load the model file from the app private storage
     */
    private suspend fun loadModel(modelName: String, modelFile: File, rpcServers: String) =
        coroutineScope {
            val loadingViaRpc = rpcServers.isNotEmpty()
            Log.i(TAG, "Loading model $modelName (RPC servers: ${rpcServers.ifEmpty { "none" }})")
            val startMs = System.currentTimeMillis()
            val loadingTicker = launch(Dispatchers.Main) {
                while (isActive) {
                    val elapsedSec = (System.currentTimeMillis() - startMs) / 1000
                    userInputEt.hint = if (loadingViaRpc) {
                        "Loading model via RPC... ${elapsedSec}s (uploading weights, can take minutes)"
                    } else {
                        "Loading model... ${elapsedSec}s"
                    }
                    delay(1000)
                }
            }
            try {
                withContext(Dispatchers.IO) {
                    getEngine().loadModel(modelFile.path, rpcServers)
                }
            } finally {
                loadingTicker.cancel()
            }
        }

    /**
     * Validate and send the user message into [InferenceEngine]
     */
    private fun handleUserInput() {
        userInputEt.text.toString().also { userMsg ->
            if (userMsg.isEmpty()) {
                Toast.makeText(this, "Input message is empty!", Toast.LENGTH_SHORT).show()
            } else {
                userInputEt.text = null
                isGenerating = true
                updateUiControls()

                // Update message states
                messages.add(Message(UUID.randomUUID().toString(), userMsg, true))
                lastAssistantMsg.clear()
                messages.add(Message(UUID.randomUUID().toString(), lastAssistantMsg.toString(), false))
                workerNotifier.emit("prompt") { put("text", userMsg) }

                generationJob = lifecycleScope.launch(Dispatchers.Default) {
                    val turn = ++turnCounter
                    var turnTokens = 0
                    val startMs = System.currentTimeMillis()
                    updateTokenStatsUi(turn, 0, 0L, "generating...")
                    getEngine().sendUserPrompt(userMsg)
                        .onCompletion {
                            val elapsedMs = System.currentTimeMillis() - startMs
                            updateTokenStatsUi(turn, turnTokens, elapsedMs, "done")
                            val answer = lastAssistantMsg.toString()
                            if (answer.isNotEmpty()) {
                                workerNotifier.emit("answer") { put("text", answer) }
                            }
                            appendUiToken(formatTokenFooter(turnTokens, elapsedMs))
                            withContext(Dispatchers.Main) {
                                isGenerating = false
                                updateUiControls()
                            }
                        }.collect { token ->
                            turnTokens++
                            totalGeneratedTokens++
                            appendUiToken(token)
                            updateTokenStatsUi(turn, turnTokens, System.currentTimeMillis() - startMs, "generating...")
                        }
                }
            }
        }
    }

    /**
     * Run a benchmark with the model file
     */
    @Deprecated("This benchmark doesn't accurately indicate GUI performance expected by app developers")
    private suspend fun runBenchmark(modelName: String, modelFile: File) =
        withContext(Dispatchers.Default) {
            Log.i(TAG, "Starts benchmarking $modelName")
            withContext(Dispatchers.Main) {
                userInputEt.hint = "Running benchmark..."
            }
            getEngine().bench(
                pp=BENCH_PROMPT_PROCESSING_TOKENS,
                tg=BENCH_TOKEN_GENERATION_TOKENS,
                pl=BENCH_SEQUENCE,
                nr=BENCH_REPETITION
            ).let { result ->
                messages.add(Message(UUID.randomUUID().toString(), result, false))
                withContext(Dispatchers.Main) {
                    messageAdapter.notifyItemChanged(messages.size - 1)
                }
            }
        }

    /**
     * Create the `models` directory if not exist.
     */
    private fun ensureModelsDirectory() =
        File(filesDir, DIRECTORY_MODELS).also {
            if (it.exists() && !it.isDirectory) { it.delete() }
            if (!it.exists()) { it.mkdir() }
        }

    override fun onStop() {
        generationJob?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        // Stop HTTP servers when app destroys
        httpServer?.stop(100, 100)
        workerStatusServer?.stop(100, 100)
        workerStatusServer = null
        engine?.destroy()
        super.onDestroy()
    }

    companion object {
        private val TAG = MainActivity::class.java.simpleName

        private const val DIRECTORY_MODELS = "models"
        private const val FILE_EXTENSION_GGUF = ".gguf"
        private const val WORKER_STATUS_PORT = 8091
        private const val WORKER_LOG_MAX_LINES = 8
        private const val RPC_CLIENT_POLL_MS = 350L

        private const val BENCH_PROMPT_PROCESSING_TOKENS = 512
        private const val BENCH_TOKEN_GENERATION_TOKENS = 128
        private const val BENCH_SEQUENCE = 1
        private const val BENCH_REPETITION = 3
    }
}

fun GgufMetadata.filename() = when {
    basic.name != null -> {
        basic.name?.let { name ->
            basic.sizeLabel?.let { size ->
                "$name-$size"
            } ?: name
        }
    }
    architecture?.architecture != null -> {
        architecture?.architecture?.let { arch ->
            basic.uuid?.let { uuid ->
                "$arch-$uuid"
            } ?: "$arch-${System.currentTimeMillis()}"
        }
    }
    else -> {
        "model-${System.currentTimeMillis().toHexString()}"
    }
}
