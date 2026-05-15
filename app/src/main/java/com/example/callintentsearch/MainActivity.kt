package com.example.callintentsearch

import android.os.Bundle
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import android.Manifest
import android.content.pm.PackageManager
import android.util.Log
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var transcriber: LiteRTLMCallTranscriber
    private lateinit var contactSearchHelper: ContactSearchHelper
    private lateinit var statusTextView: TextView
    private lateinit var transcriptTextView: TextView
    private lateinit var scrollView: ScrollView
    private lateinit var startTestButton: Button

    private val conversationTurns = generateMock50TurnConversation()
    private var turnIndex = 0
    private var isTestRunning = false

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { permissions ->
        if (permissions[Manifest.permission.READ_CONTACTS] == true) {
            startTest()
        } else {
            Toast.makeText(this, "Contacts permission required for testing", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.main)) { v, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(systemBars.left, systemBars.top, systemBars.right, systemBars.bottom)
            insets
        }

        statusTextView = findViewById(R.id.statusTextView)
        transcriptTextView = findViewById(R.id.transcriptTextView)
        scrollView = findViewById(R.id.scrollView)
        startTestButton = findViewById(R.id.startTestButton)

        transcriber = LiteRTLMCallTranscriber(this)
        contactSearchHelper = ContactSearchHelper(contentResolver)

        startTestButton.setOnClickListener {
            if (isTestRunning) {
                Toast.makeText(this, "Test already running", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            if (checkPermissions()) {
                startTest()
            } else {
                requestPermissions()
            }
        }
    }

    private fun checkPermissions(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestPermissions() {
        permissionLauncher.launch(arrayOf(Manifest.permission.READ_CONTACTS))
    }

    private fun startTest() {
        if (isTestRunning) return
        isTestRunning = true
        startTestButton.isEnabled = false
        turnIndex = 0
        transcriptTextView.text = ""

        lifecycleScope.launch {
            appendToTranscript("\n========================================")
            appendToTranscript("🧪 STARTING 50-TURN SIMULATION")
            appendToTranscript("========================================\n")

            try {
                // Initialize LiteRT-LM
                appendToTranscript("⏳ Initializing LiteRT-LM (engine load may take 10–15 seconds)...")
                withContext(Dispatchers.IO) {
                    transcriber.initialize()
                }
                appendToTranscript("✅ LiteRT-LM ready!\n")

                // Process each turn
                for ((index, turn) in conversationTurns.withIndex()) {
                    turnIndex = index + 1
                    val turnText = "${turn.speaker}: ${turn.text}"
                    appendToTranscript(turnText)

                    transcriber.processConversationSegment(
                        transcriptText = turnText,
                        isFinal = true,
                        callback = object : LiteRTLMCallTranscriber.ContactExtractionCallback {
                            override fun onContactRequestDetected(personName: String, contactType: String, fullContext: String) {
                                appendToTranscript("🎯 ➔ CONTACT DETECTED: $personName (type: $contactType)")
                                // Search the contact in the address book
                                searchAndDisplayContact(personName)
                            }

                            override fun onNoIntentDetected() {
                                // Nothing to show – keep the log clean
                            }

                            override fun onError(error: String) {
                                appendToTranscript("❌ Error: $error")
                            }

                            override fun onTranscriptionUpdate(partialText: String) {
                                // Used for live streaming; not needed in this simulation
                            }
                        }
                    )

                    // Realistic call pacing
                    delay(1500)
                }

                appendToTranscript("\n========================================")
                appendToTranscript("🏁 SIMULATION COMPLETE – 50 TURN PROCESSED")
                appendToTranscript("========================================")

                // Show final summary
                val history = transcriber.getConversationHistory()
                val pendingIntents = transcriber.getPendingIntents()
                appendToTranscript("\n📊 SUMMARY:")
                appendToTranscript("   • Turns processed: ${history.size}")
                appendToTranscript("   • Pending intents: ${pendingIntents.size}")
                if (pendingIntents.isNotEmpty()) {
                    appendToTranscript("   • Pending contact requests:")
                    pendingIntents.forEach {
                        appendToTranscript("       - ${it.personName} (${it.contactType})")
                    }
                }

            } catch (e: Exception) {
                appendToTranscript("❌ Initialization failed: ${e.message}")
                Log.e("TestCallActivity", "Error: ${e.message}", e)
            } finally {
                isTestRunning = false
                startTestButton.isEnabled = true
                transcriber.shutdown()
            }
        }
    }

    private fun searchAndDisplayContact(personName: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val contactInfo = contactSearchHelper.searchContactByName(personName)
            withContext(Dispatchers.Main) {
                if (contactInfo != null) {
                    appendToTranscript("   📞 Contact found in address book:")
                    appendToTranscript("      Name: ${contactInfo.displayName}")
                    if (contactInfo.phoneNumbers.isNotEmpty()) {
                        appendToTranscript("      Phone: ${contactInfo.phoneNumbers.joinToString(", ")}")
                    }
                    if (contactInfo.emailAddresses.isNotEmpty()) {
                        appendToTranscript("      Email: ${contactInfo.emailAddresses.joinToString(", ")}")
                    }
                } else {
                    appendToTranscript("   ⚠️  No contact found for '$personName' in address book")
                }
            }
        }
    }

    private fun appendToTranscript(text: String) {
        runOnUiThread {
            transcriptTextView.append("$text\n")
            scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    private fun generateMock50TurnConversation(): List<CallTurn> {
        val turns = mutableListOf<CallTurn>()

        // Turns 1–10: Opening and small talk
        turns.add(CallTurn("Agent", "Hello, thank you for calling support. How can I help you today?"))
        turns.add(CallTurn("Caller", "Hi, I'm having trouble with my account login."))
        turns.add(CallTurn("Agent", "I'm sorry to hear that. Can I have your account email?"))
        turns.add(CallTurn("Caller", "It's johndoe@example.com."))
        turns.add(CallTurn("Agent", "Thanks. Let me check your account. One moment..."))
        turns.add(CallTurn("Agent", "I see your account is locked due to multiple failed attempts."))
        turns.add(CallTurn("Caller", "Oh no, can you unlock it?"))
        turns.add(CallTurn("Agent", "Of course. I just need to verify a few details."))
        turns.add(CallTurn("Caller", "Sure, what do you need?"))
        turns.add(CallTurn("Agent", "What's your date of birth?"))

        // Turns 11–20: Verification
        turns.add(CallTurn("Caller", "It's March 15, 1985."))
        turns.add(CallTurn("Agent", "Thank you. And the last 4 digits of your phone number?"))
        turns.add(CallTurn("Caller", "7890."))
        turns.add(CallTurn("Agent", "Perfect. I've unlocked your account. You should be able to log in now."))
        turns.add(CallTurn("Caller", "Great, thank you! Actually, while I have you..."))
        turns.add(CallTurn("Caller", "I also need to update my billing address."))
        turns.add(CallTurn("Agent", "I can help with that. What's the new address?"))
        turns.add(CallTurn("Caller", "123 Main St, Apt 4B, Springfield."))
        turns.add(CallTurn("Agent", "Updated. Anything else?"))
        turns.add(CallTurn("Caller", "Yes, one more thing."))

        // Turns 21–26: Leading to the contact request
        turns.add(CallTurn("Caller", "My colleague referred me to your service."))
        turns.add(CallTurn("Agent", "That's great to hear. Who referred you?"))
        turns.add(CallTurn("Caller", "Kunu. She said she has an account with you."))
        turns.add(CallTurn("Agent", "Ah yes, Kunu is a valued customer."))
        turns.add(CallTurn("Caller", "I wanted to get her contact info so I can thank her properly."))
        turns.add(CallTurn("Caller", "Actually, could you give me Kunu's email address?"))

        // Turn 27: The contact request
        turns.add(CallTurn("Caller", "I need to reach out to her about the referral bonus. What is her contact?"))

        // Turns 28–30: Agent response
        turns.add(CallTurn("Agent", "I understand, but for privacy reasons I can't share other customers' contact info."))
        turns.add(CallTurn("Caller", "Oh, that's disappointing. Can you at least give me her office phone?"))
        turns.add(CallTurn("Agent", "I'm sorry, I'm not authorized to disclose that."))

        // Turns 31–40: Resolution and closing
        turns.add(CallTurn("Caller", "Okay, I understand. Could you send her a message on my behalf?"))
        turns.add(CallTurn("Agent", "Yes, I can forward a message. What would you like to say?"))
        turns.add(CallTurn("Caller", "Just tell her John says thanks for the referral."))
        turns.add(CallTurn("Agent", "Message sent. Is there anything else I can help with?"))
        turns.add(CallTurn("Caller", "No, that's all. Thanks for unlocking my account."))
        turns.add(CallTurn("Agent", "You're welcome. Have a great day!"))
        turns.add(CallTurn("Caller", "You too. Goodbye."))
        turns.add(CallTurn("Agent", "Goodbye."))

        // Turns 41–50: Filler to reach 50 turns
        for (i in 41..50) {
            turns.add(CallTurn("Agent", "Thank you for your patience. Is there anything else?"))
            turns.add(CallTurn("Caller", "No, that's all for now."))
        }

        return turns.take(50)
    }

    data class CallTurn(val speaker: String, val text: String)
}