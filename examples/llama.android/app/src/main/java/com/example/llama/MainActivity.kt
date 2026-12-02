package com.example.llama

import android.content.ClipData
import android.content.ClipboardManager
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import com.arm.aichat.gguf.FileType
import com.arm.aichat.gguf.GgufMetadata
import com.arm.aichat.gguf.GgufMetadataReader
import com.arm.aichat.isModelLoaded
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class MainActivity : AppCompatActivity() {

    private sealed class ModelState {
        object None : ModelState()
        data class Busy(val status: String) : ModelState()
        object Ready : ModelState()
    }

    // Views
    private lateinit var titleTv: TextView
    private lateinit var statusTv: TextView
    private lateinit var messagesRv: RecyclerView
    private lateinit var emptyState: View
    private lateinit var emptyHint: TextView
    private lateinit var loadingProgress: ProgressBar
    private lateinit var pickModelBtn: MaterialButton
    private lateinit var suggestions: View
    private lateinit var userInputEt: EditText
    private lateinit var thinkBtn: TextView
    private lateinit var sendBtn: ImageButton

    // Engine
    private lateinit var engine: InferenceEngine
    private var generationJob: Job? = null
    private var modelState: ModelState = ModelState.None
    private var modelLabel: String? = null
    private var modelPath: String? = null

    // Conversation
    private val messages = mutableListOf<Message>()
    private val lastAssistantMsg = StringBuilder()
    private lateinit var messageAdapter: MessageAdapter
    private val isGenerating get() = generationJob?.isActive == true
    private var thinkEnabled = false

    private val prefs by lazy { getSharedPreferences(PREFS, MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        // Keep the engine alive: back press would otherwise finish the activity and free the model
        onBackPressedDispatcher.addCallback { moveTaskToBack(true) }

        bindViews()
        applyInsets()

        thinkEnabled = prefs.getBoolean(KEY_THINK, false)
        thinkBtn.isSelected = thinkEnabled
        render()

        lifecycleScope.launch(Dispatchers.Default) {
            engine = AiChat.getInferenceEngine(applicationContext)
            restoreLastModel()
        }
    }

    private fun bindViews() {
        titleTv = findViewById(R.id.title)
        statusTv = findViewById(R.id.model_status)
        messagesRv = findViewById(R.id.messages)
        emptyState = findViewById(R.id.empty_state)
        emptyHint = findViewById(R.id.empty_hint)
        loadingProgress = findViewById(R.id.loading_progress)
        pickModelBtn = findViewById(R.id.btn_pick_model)
        suggestions = findViewById(R.id.suggestions)
        userInputEt = findViewById(R.id.user_input)
        thinkBtn = findViewById(R.id.btn_think)
        sendBtn = findViewById(R.id.btn_send)

        messageAdapter = MessageAdapter(messages) { text -> copyToClipboard(text) }
        messagesRv.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        messagesRv.adapter = messageAdapter
        messagesRv.itemAnimator = null // avoid flicker while streaming

        pickModelBtn.setOnClickListener { pickModel() }
        findViewById<View>(R.id.btn_model).setOnClickListener { pickModel() }
        findViewById<View>(R.id.btn_new_chat).setOnClickListener { newChat() }

        thinkBtn.setOnClickListener {
            thinkEnabled = !thinkEnabled
            thinkBtn.isSelected = thinkEnabled
            prefs.edit().putBoolean(KEY_THINK, thinkEnabled).apply()
        }
        sendBtn.setOnClickListener { if (isGenerating) stopGeneration() else handleUserInput() }
        userInputEt.doAfterTextChanged { render() }

        listOf(R.id.suggest_1, R.id.suggest_2, R.id.suggest_3, R.id.suggest_4).forEach { id ->
            findViewById<TextView>(id).setOnClickListener { v ->
                if (modelState == ModelState.Ready && !isGenerating) {
                    userInputEt.setText((v as TextView).text)
                    handleUserInput()
                }
            }
        }
    }

    private fun applyInsets() {
        val root = findViewById<View>(R.id.main)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            v.updatePadding(top = bars.top, bottom = maxOf(bars.bottom, ime.bottom))
            insets
        }
    }

    /** Single place that syncs every view with the current state. */
    private fun render() {
        val ready = modelState == ModelState.Ready
        val busy = modelState as? ModelState.Busy

        statusTv.text = when {
            busy != null -> busy.status
            ready -> getString(R.string.status_ready, modelLabel ?: "Model")
            else -> getString(R.string.status_no_model)
        }

        val empty = messages.isEmpty()
        emptyState.visibility = if (empty) View.VISIBLE else View.GONE
        messagesRv.visibility = if (empty) View.GONE else View.VISIBLE
        loadingProgress.visibility = if (busy != null) View.VISIBLE else View.GONE
        pickModelBtn.visibility = if (modelState == ModelState.None) View.VISIBLE else View.GONE
        emptyHint.visibility = if (ready) View.GONE else View.VISIBLE
        emptyHint.text = busy?.status ?: getString(R.string.empty_hint_pick)
        suggestions.visibility = if (ready && empty) View.VISIBLE else View.GONE

        userInputEt.isEnabled = ready
        userInputEt.setHint(if (ready) R.string.input_hint else R.string.input_hint_no_model)

        if (isGenerating) {
            sendBtn.setImageResource(R.drawable.ic_stop)
            sendBtn.contentDescription = getString(R.string.cd_stop)
            sendBtn.isEnabled = true
        } else {
            sendBtn.setImageResource(R.drawable.ic_arrow_up)
            sendBtn.contentDescription = getString(R.string.cd_send)
            sendBtn.isEnabled = ready && userInputEt.text.isNotBlank()
        }
    }

    private suspend fun setModelState(state: ModelState) = withContext(Dispatchers.Main) {
        modelState = state
        render()
    }

    // ---------------------------------------------------------------- model loading

    private val getContent = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { importModel(it) }
    }

    private fun pickModel() {
        if (modelState is ModelState.Busy) return
        getContent.launch(arrayOf("*/*"))
    }

    /** Re-open the model used last time so the user does not have to pick it again. */
    private suspend fun restoreLastModel() {
        val state = withTimeoutOrNull(15_000) {
            engine.state.first { it !is InferenceEngine.State.Uninitialized && it !is InferenceEngine.State.Initializing }
        }
        val path = prefs.getString(KEY_MODEL_PATH, null)
        val label = prefs.getString(KEY_MODEL_LABEL, null)
        when {
            // activity was recreated while the singleton engine kept the model
            state?.isModelLoaded == true && path != null -> {
                modelPath = path
                modelLabel = label
                setModelState(ModelState.Ready)
            }
            state is InferenceEngine.State.Initialized && path != null && File(path).isFile -> {
                modelLabel = label
                loadModelFile(File(path))
            }
        }
    }

    private fun importModel(uri: Uri) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                setModelState(ModelState.Busy(getString(R.string.status_reading)))
                val metadata = contentResolver.openInputStream(uri)?.use {
                    GgufMetadataReader.create().readStructuredMetadata(it)
                }
                if (metadata == null) {
                    fail(getString(R.string.toast_not_gguf))
                    return@launch
                }
                Log.i(TAG, "GGUF parsed:\n$metadata")

                val (displayName, size) = queryNameAndSize(uri)
                val target = File(ensureModelsDirectory(), displayName)
                if (!target.isFile || (size > 0 && target.length() != size)) {
                    copyWithProgress(uri, target, size)
                }
                // keep only the selected model in private storage
                ensureModelsDirectory().listFiles()?.filter { it != target }?.forEach { it.delete() }

                modelLabel = describe(metadata)
                prefs.edit()
                    .putString(KEY_MODEL_PATH, target.path)
                    .putString(KEY_MODEL_LABEL, modelLabel)
                    .apply()

                stopGenerationAndWait()
                if (engine.state.value.isModelLoaded || engine.state.value is InferenceEngine.State.Error) {
                    engine.cleanUp()
                }
                withContext(Dispatchers.Main) { clearConversation() }
                loadModelFile(target)
            } catch (e: Exception) {
                Log.e(TAG, "Import failed", e)
                fail(getString(R.string.toast_load_failed, e.message ?: e.javaClass.simpleName))
            }
        }
    }

    private suspend fun loadModelFile(file: File) {
        try {
            setModelState(ModelState.Busy(getString(R.string.status_loading)))
            engine.loadModel(file.path)
            modelPath = file.path
            setModelState(ModelState.Ready)
        } catch (e: Exception) {
            Log.e(TAG, "Load failed", e)
            fail(getString(R.string.toast_load_failed, e.message ?: e.javaClass.simpleName))
        }
    }

    private suspend fun fail(message: String) {
        if (engine.state.value is InferenceEngine.State.Error) engine.cleanUp()
        setModelState(ModelState.None)
        withContext(Dispatchers.Main) {
            Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun queryNameAndSize(uri: Uri): Pair<String, Long> {
        var name = "model-${System.currentTimeMillis()}.gguf"
        var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { c ->
                if (c.moveToFirst()) {
                    c.getString(0)?.let { name = it.replace('/', '_') }
                    if (!c.isNull(1)) size = c.getLong(1)
                }
            }
        if (!name.endsWith(FILE_EXTENSION_GGUF, ignoreCase = true)) name += FILE_EXTENSION_GGUF
        return name to size
    }

    private suspend fun copyWithProgress(uri: Uri, target: File, size: Long) {
        val tmp = File(target.parentFile, target.name + ".part")
        contentResolver.openInputStream(uri)!!.use { input ->
            FileOutputStream(tmp).use { output ->
                val buf = ByteArray(1 shl 20)
                var copied = 0L
                var lastPct = -1
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    output.write(buf, 0, n)
                    copied += n
                    val pct = if (size > 0) (copied * 100 / size).toInt() else 0
                    if (pct != lastPct) {
                        lastPct = pct
                        setModelState(ModelState.Busy(getString(R.string.status_copying, pct)))
                    }
                }
            }
        }
        if (!tmp.renameTo(target)) throw IllegalStateException("Cannot move copied model")
    }

    private fun describe(m: GgufMetadata): String {
        val base = m.basic.name ?: "Model"
        val size = m.basic.sizeLabel
        val name = if (size == null || base.contains(size, ignoreCase = true)) base else "$base $size"
        val quant = FileType.fromCode(m.architecture?.fileType)
        return if (quant == FileType.UNKNOWN) name else "$name · ${quant.label}"
    }

    private fun ensureModelsDirectory() =
        File(filesDir, DIRECTORY_MODELS).also {
            if (it.exists() && !it.isDirectory) it.delete()
            if (!it.exists()) it.mkdir()
        }

    // ---------------------------------------------------------------- chat

    private fun handleUserInput() {
        val userMsg = userInputEt.text.toString().trim()
        if (userMsg.isEmpty() || modelState != ModelState.Ready || isGenerating) return

        userInputEt.text = null
        messages.add(Message(UUID.randomUUID().toString(), userMsg, isUser = true))
        lastAssistantMsg.clear()
        messages.add(Message(UUID.randomUUID().toString(), "", isUser = false, done = false))
        messageAdapter.notifyItemRangeInserted(messages.size - 2, 2)
        messagesRv.scrollToPosition(messages.size - 1)

        // Qwen3 soft switch: /no_think skips the reasoning block
        val prompt = if (thinkEnabled) userMsg else "$userMsg /no_think"

        generationJob = lifecycleScope.launch(Dispatchers.Default) {
            try {
                engine.sendUserPrompt(prompt)
                    .onCompletion { withContext(Dispatchers.Main) { finishAssistantMessage() } }
                    .collect { token ->
                        withContext(Dispatchers.Main) { appendToken(token) }
                    }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Generation failed", e)
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, R.string.toast_generation_failed, Toast.LENGTH_LONG).show()
                }
            }
        }
        render()
    }

    private fun appendToken(token: String) {
        val idx = messages.lastIndex
        if (idx < 0 || messages[idx].isUser) return
        val atBottom = !messagesRv.canScrollVertically(1)
        lastAssistantMsg.append(token)
        messages[idx] = messages[idx].copy(content = lastAssistantMsg.toString())
        messageAdapter.notifyItemChanged(idx)
        if (atBottom) messagesRv.scrollToPosition(idx)
    }

    private fun finishAssistantMessage() {
        val idx = messages.lastIndex
        if (idx >= 0 && !messages[idx].isUser && !messages[idx].done) {
            messages[idx] = messages[idx].copy(done = true)
            messageAdapter.notifyItemChanged(idx)
        }
        render()
    }

    private fun stopGeneration() {
        generationJob?.cancel()
    }

    private suspend fun stopGenerationAndWait() {
        generationJob?.cancelAndJoin()
        withTimeoutOrNull(5_000) {
            engine.state.first { it !is InferenceEngine.State.Generating && it !is InferenceEngine.State.ProcessingUserPrompt }
        }
    }

    private fun clearConversation() {
        messages.clear()
        lastAssistantMsg.clear()
        messageAdapter.notifyDataSetChanged()
        render()
    }

    /** The native chat history only resets on model load, so a new chat reloads the model (about 10 s). */
    private fun newChat() {
        if (modelState is ModelState.Busy) return
        val path = modelPath
        lifecycleScope.launch(Dispatchers.IO) {
            stopGenerationAndWait()
            withContext(Dispatchers.Main) { clearConversation() }
            if (path == null || modelState != ModelState.Ready) return@launch
            setModelState(ModelState.Busy(getString(R.string.status_resetting)))
            engine.cleanUp()
            loadModelFile(File(path))
        }
    }

    private fun copyToClipboard(text: String) {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(ClipData.newPlainText("reply", text))
        Toast.makeText(this, R.string.toast_copied, Toast.LENGTH_SHORT).show()
    }

    override fun onStop() {
        generationJob?.cancel()
        super.onStop()
    }

    override fun onDestroy() {
        // the engine is a process-wide singleton; only free it when the app is really closing
        if (isFinishing && ::engine.isInitialized) engine.destroy()
        super.onDestroy()
    }

    companion object {
        private val TAG = MainActivity::class.java.simpleName

        private const val PREFS = "chat"
        private const val KEY_MODEL_PATH = "model_path"
        private const val KEY_MODEL_LABEL = "model_label"
        private const val KEY_THINK = "think_enabled"

        private const val DIRECTORY_MODELS = "models"
        private const val FILE_EXTENSION_GGUF = ".gguf"
    }
}
