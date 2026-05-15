package com.example.callintentsearch

import android.content.Context
import android.os.Environment
import android.util.Log
import com.google.ai.edge.litertlm.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Date
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * LiteRT-LM Call Transcriber with persistent intent memory.
 * Handles continuous call conversation transcription and extracts contact info requests.
 * Based on LiteRT-LM Kotlin API.
 */
class LiteRTLMCallTranscriber(private val context: Context) {

    companion object {
        private const val TAG = "LiteRTLMTranscriber"
        private const val MODEL_FILENAME = "gemma3-1b-it-int4.litertlm"
        private const val MAX_HISTORY_TURNS = 20          // Sliding window size
        private const val MAX_PENDING_INTENTS = 5         // Keep at most 5 pending intents

        // System instruction for contact extraction
        private val SYSTEM_INSTRUCTION = """
            You are a call assistant for a live phone conversation system. Your task is to:

            1. Transcribe and understand ongoing call conversations
            2. Detect when a person is requesting contact information (phone numbers, email addresses, physical addresses)
            3. Extract the name of the person whose contact information is being requested

            IMPORTANT RULES:
            - ONLY respond when you detect a contact information request
            - If no contact request is detected, respond with {"intent": "none"}
            - When contact request is detected, respond with a clean JSON object only
            - Do NOT add any other text, explanations, or markdown formatting
            - Just output the JSON object

            Example outputs:
            {"intent": "contact_request", "person_name": "John Smith", "contact_type": "phone"}
            {"intent": "contact_request", "person_name": "Sarah Johnson", "contact_type": "email"}
            {"intent": "contact_request", "person_name": "ABC Company", "contact_type": "address"}
            {"intent": "none"}

            The contact_type can be: "phone", "email", "address", or "unspecified"
            The person_name should be the exact name mentioned in the conversation
        """.trimIndent()
    }

    private var engine: Engine? = null
    private var conversation: Conversation? = null
    private val conversationHistory = ConcurrentLinkedQueue<ConversationTurn>()
    private var isInitialized = false
    private var currentConversationId: String? = null

    // For synchronizing inference and handling overlapping transcript segments
    private val inferenceMutex = Mutex()
    private var activeInferenceJob: Job? = null

    // Pending intents that survive beyond the sliding window
    private val pendingIntents = mutableListOf<ContactExtractionResult>()

    // Callback interface
    interface ContactExtractionCallback {
        fun onContactRequestDetected(personName: String, contactType: String, fullContext: String)
        fun onNoIntentDetected()
        fun onError(error: String)
        fun onTranscriptionUpdate(partialText: String)
    }

    data class ConversationTurn(
        val timestamp: Date,
        val speaker: String,     // "caller" or "agent"
        val text: String,
        val isComplete: Boolean = true
    )

    data class ContactExtractionResult(
        val hasContactIntent: Boolean,
        val personName: String? = null,
        val contactType: String? = null,
        val rawResponse: String = ""
    )

    /**
     * Initialize the LiteRT-LM engine and conversation.
     * Should be called on a background coroutine.
     */
    suspend fun initialize(onComplete: () -> Unit = {}) = withContext(Dispatchers.IO) {
        try {
            val modelPath = getModelPath()
            if (!File(modelPath).exists()) {
                throw IllegalStateException("Model not found at: $modelPath. Download the model first.")
            }

            val engineConfig = EngineConfig(
                modelPath = modelPath,
                backend = Backend.CPU(),
                cacheDir = context.cacheDir.absolutePath
            )

            engine = Engine(engineConfig).apply { initialize() }
            Log.d(TAG, "Engine initialized")

            val conversationConfig = ConversationConfig(
                systemInstruction = Contents.of(SYSTEM_INSTRUCTION),
                samplerConfig = SamplerConfig(
                    topK = 40,
                    topP = 0.95,
                    temperature = 0.3
                )
            )

            conversation = engine!!.createConversation(conversationConfig)
            currentConversationId = UUID.randomUUID().toString()
            isInitialized = true

            onComplete()
        } catch (e: Exception) {
            Log.e(TAG, "Initialization failed: ${e.message}", e)
            isInitialized = false
            throw e
        }
    }

    /**
     * Process a conversation segment (partial or final).
     */
    fun processConversationSegment(
        transcriptText: String,
        isFinal: Boolean,
        callback: ContactExtractionCallback
    ) {
        if (!isInitialized) {
            callback.onError("LiteRT-LM not initialized. Call initialize() first.")
            return
        }

        // Cancel previous inference job if a new one arrives (especially for partials)
        activeInferenceJob?.cancel()

        activeInferenceJob = CoroutineScope(Dispatchers.IO).launch {
            try {
                // Ensure only one inference runs at a time to satisfy role alternation 
                // and hardware constraints.
                inferenceMutex.withLock {
                    val contextualizedPrompt = buildContextualizedPromptWithMemory(transcriptText, isFinal)

                    // Create a fresh conversation for EACH extraction request.
                    // This avoids the "roles must alternate" error by ensuring a clean System -> User turn,
                    // and prevents history bloat since we manage context manually in buildContextualizedPromptWithMemory.
                    val conversationConfig = ConversationConfig(
                        systemInstruction = Contents.of(SYSTEM_INSTRUCTION),
                        samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = 0.3)
                    )
                    
                    val session = engine?.createConversation(conversationConfig) ?: return@withLock
                    
                    try {
                        session.sendMessageAsync(contextualizedPrompt)
                            .catch { error ->
                                Log.e(TAG, "Model inference error: ${error.message}", error)
                                withContext(Dispatchers.Main) {
                                    callback.onError("Model inference failed: ${error.message}")
                                }
                            }
                            .collect { response ->
                                // Safely extract text from response
                                val responseText = try {
                                    // toString() often provides a safe representation in LiteRT-LM if text is packed
                                    response.toString() 
                                } catch (e: Exception) { "" }
                                
                                val result = parseModelResponse(responseText)

                                if (result.hasContactIntent && result.personName != null) {
                                    // Store the intent persistently
                                    pendingIntents.add(result)
                                    while (pendingIntents.size > MAX_PENDING_INTENTS) {
                                        pendingIntents.removeAt(0)
                                    }
                                    Log.d(TAG, "Intent stored. Pending: ${pendingIntents.size}")

                                    withContext(Dispatchers.Main) {
                                        callback.onContactRequestDetected(
                                            result.personName,
                                            result.contactType ?: "unspecified",
                                            transcriptText
                                        )
                                    }
                                } else {
                                    withContext(Dispatchers.Main) {
                                        callback.onNoIntentDetected()
                                    }
                                }
                            }
                    } finally {
                        session.close()
                    }
                }

                if (isFinal) {
                    conversationHistory.add(ConversationTurn(Date(), "caller", transcriptText))
                    while (conversationHistory.size > MAX_HISTORY_TURNS) {
                        conversationHistory.poll()
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        callback.onTranscriptionUpdate(transcriptText)
                    }
                }
            } catch (e: Exception) {
                if (e !is CancellationException) {
                    Log.e(TAG, "Processing error: ${e.message}", e)
                    withContext(Dispatchers.Main) {
                        callback.onError("Processing error: ${e.message}")
                    }
                }
            }
        }
    }

    /**
     * Builds a prompt that includes recent conversation and persistent memory.
     */
    private fun buildContextualizedPromptWithMemory(currentText: String, isFinal: Boolean): String {
        val recentContext = if (conversationHistory.isNotEmpty()) {
            val historyList = conversationHistory.toList()
            val lastTurns = historyList.takeLast(MAX_HISTORY_TURNS)
            "Recent conversation:\n" + lastTurns.joinToString("\n") { turn ->
                "${turn.speaker}: ${turn.text}"
            }
        } else {
            ""
        }

        val intentMemory = if (pendingIntents.isNotEmpty()) {
            "\n\n⚠️ IMPORTANT: The following contact requests were detected earlier:\n" +
                    pendingIntents.mapIndexed { i, intent ->
                        "${i+1}. Person: ${intent.personName}, Contact type: ${intent.contactType}"
                    }.joinToString("\n")
        } else {
            ""
        }

        return buildString {
            if (recentContext.isNotBlank()) append(recentContext)
            if (intentMemory.isNotBlank()) append(intentMemory)
            append("\n\nCurrent segment: $currentText\n")
            if (!isFinal) append("(Partial transcript)\n")
            append("\nYour task: Extract any contact requests in JSON format.")
        }
    }

    private fun parseModelResponse(response: String): ContactExtractionResult {
        return try {
            val cleaned = response.trim()
                .replace("```json", "")
                .replace("```", "")
                .trim()
            val json = JSONObject(cleaned)

            when (json.optString("intent")) {
                "contact_request" -> ContactExtractionResult(
                    hasContactIntent = true,
                    personName = json.optString("person_name").takeIf { it.isNotEmpty() },
                    contactType = json.optString("contact_type"),
                    rawResponse = cleaned
                )
                else -> ContactExtractionResult(hasContactIntent = false, rawResponse = cleaned)
            }
        } catch (e: Exception) {
            val hasContactIntent = response.contains(Regex("contact|phone|email|address", RegexOption.IGNORE_CASE))
            ContactExtractionResult(
                hasContactIntent = hasContactIntent,
                rawResponse = response
            )
        }
    }

    fun clearPendingIntent(personName: String) {
        pendingIntents.removeAll { it.personName.equals(personName, ignoreCase = true) }
    }

    fun clearAllPendingIntents() {
        pendingIntents.clear()
    }

    suspend fun resetConversation() {
        withContext(Dispatchers.IO) {
            activeInferenceJob?.cancel()
            conversation?.close()
            conversationHistory.clear()

            val conversationConfig = ConversationConfig(
                systemInstruction = Contents.of(SYSTEM_INSTRUCTION),
                samplerConfig = SamplerConfig(topK = 40, topP = 0.95, temperature = 0.3)
            )
            conversation = engine?.createConversation(conversationConfig)
            currentConversationId = UUID.randomUUID().toString()
            clearAllPendingIntents()
        }
    }

    fun shutdown() {
        activeInferenceJob?.cancel()
        conversation?.close()
        engine?.close()
        conversationHistory.clear()
        pendingIntents.clear()
        isInitialized = false
    }

    private fun getModelPath(): String {
        return File(context.getExternalFilesDir(null), "litert_models/$MODEL_FILENAME").absolutePath
    }

    fun isModelAvailable(): Boolean = File(getModelPath()).exists()

    fun getConversationHistory(): List<ConversationTurn> = conversationHistory.toList()
    fun getPendingIntents(): List<ContactExtractionResult> = pendingIntents.toList()
}
