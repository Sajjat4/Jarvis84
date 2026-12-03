package com.jarvis.assistant.network

import android.util.Base64
import android.util.Log
import com.jarvis.assistant.data.model.*
import kotlinx.coroutines.*
import okhttp3.*
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class GeminiLiveWebSocket(
    private val apiKey: String,
    private val model: String,
    private val voiceName: String,
    private val systemPrompt: String,
    private val listener: Listener
) {
    interface Listener {
        fun onConnectionStateChanged(status: String)
        fun onAudioDataReceived(pcmData: ByteArray)
        fun onAssistantTextReceived(textChunk: String)
        fun onUserTextReceived(textChunk: String)
        fun onInterrupted()
        fun onTurnCompleted()
        fun onError(message: String, isFatal: Boolean = false, errorCode: String? = null)
        fun onToolCall(callId: String, name: String, args: JSONObject)
        fun onThinkingReceived(thoughtChunk: String, isLeak: Boolean = false) {}
        fun onSetupAccepted(model: String, thinkingMode: String) {}
        fun onSetupConfigFallback(model: String, fromMode: String, toMode: String, reason: String) {}
        fun onQuotaExceeded(failedKey: String, reason: String): Boolean = false
        fun onInvalidApiKey(failedKey: String, reason: String): Boolean = false
    }

    companion object {
        private const val TAG = "GeminiLiveWebSocket"
        private val liveConnectionPool: ConnectionPool by lazy {
            ConnectionPool(5, 5, TimeUnit.MINUTES)
        }

        // Shared OkHttpClient across all sessions — reuses connection pool, DNS cache, and TLS sessions
        // Generous 15s connect/write/ping timeouts keep slow cellular/weak-Wi-Fi networks stable without false drops
        private val sharedClient: OkHttpClient by lazy {
            com.jarvis.assistant.automation.network.NetworkRecoveryManager.registerConnectionPoolReset(
                "GeminiLiveWebSocket"
            ) {
                evictStaleConnections()
            }
            OkHttpClient.Builder()
                .connectionPool(liveConnectionPool)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .connectTimeout(15, TimeUnit.SECONDS)
                .writeTimeout(15, TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .pingInterval(15, TimeUnit.SECONDS)
                .build()
        }

        internal fun computeReconnectBackoffMs(attempt: Int, requestedDelayMs: Long): Long {
            if (requestedDelayMs in 1L..200L) return requestedDelayMs
            return when (attempt.coerceAtLeast(0)) {
                0 -> requestedDelayMs.coerceAtLeast(350L)
                1 -> 1_200L
                2 -> 2_500L
                else -> 5_000L
            }
        }

        private val lastPreWarmAtMs = AtomicLong(0L)

        fun evictStaleConnections() {
            lastPreWarmAtMs.set(0L)
            runCatching { liveConnectionPool.evictAll() }
            runCatching { sharedClient.connectionPool.evictAll() }
        }

        /**
         * Pre-warms DNS resolution, TCP, and TLS session cache for generativelanguage.googleapis.com
         * on the shared OkHttpClient so live WebSocket handshakes connect much faster.
         */
        fun preWarmConnection(force: Boolean = false) {
            val now = android.os.SystemClock.elapsedRealtime()
            val prev = lastPreWarmAtMs.get()
            if (!force && now - prev < 30_000L) return
            if (!lastPreWarmAtMs.compareAndSet(prev, now)) return
            try {
                val request = Request.Builder()
                    .url("https://generativelanguage.googleapis.com/")
                    .head()
                    .build()
                sharedClient.newCall(request).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: java.io.IOException) {
                        // Best-effort warm-up only
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.close()
                    }
                })
            } catch (_: Exception) {}
        }
    }

    private val client = sharedClient

    private var activeModel: String = GeminiConstants.resolveExactModel(model)
    private var thinkingMode: ThinkingConfigPolicy.Mode = ThinkingConfigPolicy.initialModeForModel(activeModel)
    private var includeRealtimeInputConfig: Boolean = true

    private var webSocket: WebSocket? = null
    private val isConnected = AtomicBoolean(false)
    private val isSetupComplete = AtomicBoolean(false)
    private val isManuallyStopped = AtomicBoolean(false)
    private val isPausedForOffline = AtomicBoolean(false)
    private val isConnecting = AtomicBoolean(false)
    private val reconnectAttempts = java.util.concurrent.atomic.AtomicInteger(0)
    private val connectedNetworkGeneration = AtomicLong(-1L)
    private var coroutineScope: CoroutineScope? = null

    private var sessionRenewalJob: Job? = null
    private var reconnectJob: Job? = null
    var promptProvider: (() -> String)? = null

    fun isSessionReady(): Boolean = isConnected.get() && isSetupComplete.get()

    fun isConnectionOrHandshakeActive(): Boolean =
        isConnecting.get() || isConnected.get() || reconnectJob?.isActive == true

    fun connect(scope: CoroutineScope) {
        coroutineScope = scope
        isManuallyStopped.set(false)
        isPausedForOffline.set(false)
        reconnectAttempts.set(0)
        initiateConnection()
    }

    private fun initiateConnection() {
        if (isManuallyStopped.get()) return
        if (!com.jarvis.assistant.automation.network.NetworkRecoveryManager.isNetworkCurrentlyPermitted()) {
            val assessment = com.jarvis.assistant.automation.network.NetworkRecoveryManager.latestAssessment.value
            val statusLabel = when {
                assessment.isCaptivePortal -> "CAPTIVE PORTAL"
                else -> "OFFLINE"
            }
            Log.i(TAG, "Skipping WebSocket connect ($statusLabel); waiting for permitted network.")
            isPausedForOffline.set(true)
            isConnecting.set(false)
            listener.onConnectionStateChanged(statusLabel)
            return
        }
        isPausedForOffline.set(false)
        if (apiKey.isBlank()) {
            Log.e(TAG, "Gemini API Key is empty. Aborting connection.")
            listener.onError("Gemini API Key is missing. Please configure it in Settings.", isFatal = true, errorCode = "API_KEY_MISSING")
            listener.onConnectionStateChanged("OFFLINE")
            return
        }

        val targetGen = com.jarvis.assistant.automation.network.NetworkRecoveryManager.networkGeneration.value
        isConnecting.set(true)
        listener.onConnectionStateChanged("CONNECTING...")

        try {
            val url = "${GeminiConstants.WS_BASE_URL}?key=$apiKey"
            val request = Request.Builder()
                .url(url)
                .build()

            webSocket = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    Log.d(TAG, "WebSocket connected to Gemini Live (netGen=$targetGen). Sending BidiSetup...")
                    isConnecting.set(false)
                    isConnected.set(true)
                    isSetupComplete.set(false)
                    isPausedForOffline.set(false)
                    connectedNetworkGeneration.set(targetGen)
                    reconnectAttempts.set(0)
                    listener.onConnectionStateChanged("CONFIGURING...")
                    // Send setup message FIRST before enabling audio streaming
                    sendSetupMessage(webSocket)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    handleIncomingMessage(text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    handleIncomingMessage(bytes.utf8())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    Log.d(TAG, "WebSocket closing: $code / $reason")
                    webSocket.close(1000, null)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    Log.d(TAG, "WebSocket closed: $code / $reason")
                    isConnecting.set(false)
                    isConnected.set(false)
                    isSetupComplete.set(false)
                    stopTimers()

                    val isApiKeyError = reason.contains("API_KEY_INVALID", ignoreCase = true) ||
                                       reason.contains("API key not valid", ignoreCase = true) ||
                                       reason.contains("API key", ignoreCase = true) ||
                                       reason.contains("key invalid", ignoreCase = true)
                    if (isApiKeyError) {
                        Log.e(TAG, "Gemini rejected session due to invalid API key (code=$code, reason=$reason)")
                        if (listener.onInvalidApiKey(apiKey, reason)) {
                            listener.onConnectionStateChanged("ROTATING KEY...")
                            return
                        }
                        listener.onError("Invalid API Key: Google rejected the key. Please verify your Gemini API key in Settings.", isFatal = true, errorCode = "API_KEY_INVALID")
                        listener.onConnectionStateChanged("ERROR • INVALID KEY")
                        return
                    }

                    val isQuotaError = reason.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                                       reason.contains("quota", ignoreCase = true) ||
                                       reason.contains("rate limit", ignoreCase = true)
                    if (isQuotaError) {
                        Log.w(TAG, "Gemini rate-limited or quota exhausted (code=$code, reason=$reason).")
                        if (listener.onQuotaExceeded(apiKey, reason)) {
                            listener.onConnectionStateChanged("SWITCHING KEY...")
                            return
                        }
                        listener.onConnectionStateChanged("COOLDOWN • RETRYING")
                        scheduleReconnect()
                        return
                    }

                    if (code == 1007 || code == 1008) {
                        val isVideoFieldError = reason.contains("video", ignoreCase = true) ||
                            reason.contains("media", ignoreCase = true) ||
                            reason.contains("frame", ignoreCase = true)
                        if (isVideoFieldError && !useLegacyMediaChunksFormat && !isManuallyStopped.get()) {
                            useLegacyMediaChunksFormat = true
                            Log.w(TAG, "Video field rejected by model ($reason); switching to mediaChunks fallback and reconnecting.")
                            listener.onConnectionStateChanged("RECONNECTING...")
                            scheduleReconnect(delayMs = 25L)
                            return
                        }
                        val nextThinkingFallback = ThinkingConfigPolicy.nextFallbackOn1008(thinkingMode, reason)
                        val isRealtimeInputFieldError = includeRealtimeInputConfig && (
                            reason.contains("realtime_input_config", ignoreCase = true) ||
                                reason.contains("automatic_activity_detection", ignoreCase = true) ||
                                reason.contains("activity_detection", ignoreCase = true) ||
                                (thinkingMode == ThinkingConfigPolicy.Mode.NONE && reason.contains("unknown field", ignoreCase = true))
                            )
                        if (isRealtimeInputFieldError) {
                            Log.w(TAG, "Model $activeModel does not accept realtime_input_config ($reason); retrying cleanly without it.")
                            includeRealtimeInputConfig = false
                            listener.onConnectionStateChanged("RECONNECTING...")
                            scheduleReconnect(delayMs = 25L)
                            return
                        }
                        if (nextThinkingFallback != null) {
                            val prevMode = thinkingMode
                            thinkingMode = nextThinkingFallback
                            Log.w(TAG, "Model $activeModel rejected thinking config $prevMode ($reason); falling back to $nextThinkingFallback.")
                            listener.onSetupConfigFallback(activeModel, prevMode.name, nextThinkingFallback.name, reason)
                            listener.onConnectionStateChanged("RECONNECTING...")
                            scheduleReconnect(delayMs = 25L)
                            return
                        }
                        if (isVideoFieldError && !isManuallyStopped.get()) {
                            listener.onConnectionStateChanged("RECONNECTING...")
                            scheduleReconnect(delayMs = 150L)
                            return
                        }
                        listener.onError("Model $activeModel rejected setup: $reason", isFatal = true, errorCode = "SETUP_REJECTED")
                        listener.onConnectionStateChanged("OFFLINE")
                    } else if (!isManuallyStopped.get()) {
                        listener.onConnectionStateChanged("RECONNECTING...")
                        scheduleReconnect()
                    } else {
                        listener.onConnectionStateChanged("OFFLINE")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val code = response?.code ?: 0
                    val responseBody = try { response?.body?.string() } catch (_: Exception) { null }
                    val errorMsg = t.message ?: "WebSocket connection failure"
                    Log.e(TAG, "WebSocket failure: code=$code, errorMsg=$errorMsg, body=$responseBody", t)
                    isConnecting.set(false)
                    isConnected.set(false)
                    isSetupComplete.set(false)
                    stopTimers()

                    val isApiKeyError = code == 400 || code == 401 || code == 403 ||
                            errorMsg.contains("400") || errorMsg.contains("403") || errorMsg.contains("401") ||
                            errorMsg.contains("API_KEY_INVALID", ignoreCase = true) ||
                            errorMsg.contains("API key not valid", ignoreCase = true) ||
                            (responseBody?.contains("API_KEY_INVALID", ignoreCase = true) == true) ||
                            (responseBody?.contains("API key not valid", ignoreCase = true) == true)

                    val isQuotaError = code == 429 ||
                            errorMsg.contains("429") ||
                            errorMsg.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                            errorMsg.contains("quota", ignoreCase = true) ||
                            (responseBody?.contains("RESOURCE_EXHAUSTED", ignoreCase = true) == true)

                    if (isApiKeyError) {
                        Log.e(TAG, "Fatal failure: Invalid API Key (HTTP $code: $errorMsg)")
                        if (listener.onInvalidApiKey(apiKey, responseBody ?: errorMsg)) {
                            listener.onConnectionStateChanged("ROTATING KEY...")
                            return
                        }
                        listener.onError("Invalid API Key: Google rejected the key. Please verify your Gemini API key in Settings.", isFatal = true, errorCode = "API_KEY_INVALID")
                        listener.onConnectionStateChanged("ERROR • INVALID KEY")
                        return
                    }

                    if (isQuotaError) {
                        Log.w(TAG, "Quota / rate limit hit (HTTP $code: $errorMsg).")
                        if (listener.onQuotaExceeded(apiKey, responseBody ?: errorMsg)) {
                            listener.onConnectionStateChanged("SWITCHING KEY...")
                            return
                        }
                        listener.onConnectionStateChanged("COOLDOWN • RETRYING")
                        scheduleReconnect()
                        return
                    }

                    if (!isManuallyStopped.get()) {
                        val permittedNow = com.jarvis.assistant.automation.network.NetworkRecoveryManager.isNetworkCurrentlyPermitted()
                        val assessment = com.jarvis.assistant.automation.network.NetworkRecoveryManager.latestAssessment.value
                        val attempt = reconnectAttempts.get()
                        val diagnostic = com.jarvis.assistant.automation.network.NetworkDiagnosticsClassifier.classifyOperationFailure(
                            assessment = assessment,
                            throwable = t,
                            errorMessage = errorMsg,
                            httpCode = code,
                            retryAttempt = attempt
                        )
                        if (!permittedNow ||
                            diagnostic.kind == com.jarvis.assistant.automation.network.NetworkFailureKind.NO_DEVICE_NETWORK ||
                            diagnostic.kind == com.jarvis.assistant.automation.network.NetworkFailureKind.CAPTIVE_PORTAL ||
                            diagnostic.kind == com.jarvis.assistant.automation.network.NetworkFailureKind.MOBILE_DATA_RESTRICTED
                        ) {
                            isPausedForOffline.set(true)
                            val stateLabel = if (diagnostic.kind == com.jarvis.assistant.automation.network.NetworkFailureKind.CAPTIVE_PORTAL) {
                                "CAPTIVE PORTAL"
                            } else {
                                "OFFLINE"
                            }
                            listener.onConnectionStateChanged(stateLabel)
                            if (diagnostic.kind != com.jarvis.assistant.automation.network.NetworkFailureKind.NO_DEVICE_NETWORK) {
                                listener.onError(diagnostic.userMessage, isFatal = false, errorCode = diagnostic.errorCode)
                            }
                        } else {
                            isPausedForOffline.set(false)
                            evictStaleConnections()
                            listener.onConnectionStateChanged("RECONNECTING...")
                            // Avoid flashing scary "Net problem / CONNECTION DROP" on first brief transient blip;
                            // silently auto-retry in the background and only surface persistent endpoint/timeout diagnostics.
                            if (diagnostic.shouldShowErrorCard) {
                                listener.onError(diagnostic.userMessage, isFatal = false, errorCode = diagnostic.errorCode)
                            }
                            scheduleReconnect()
                        }
                    } else {
                        listener.onConnectionStateChanged("OFFLINE")
                    }
                }
            })
        } catch (e: Exception) {
            Log.e(TAG, "Error initiating WebSocket connection: ${e.message}", e)
            isConnecting.set(false)
            listener.onError("Connection failed: ${e.message}", isFatal = true, errorCode = "CONNECTION_FAILED")
            listener.onConnectionStateChanged("OFFLINE")
        }
    }

    private fun sendSetupMessage(ws: WebSocket) {
        val effectivePrompt = systemPrompt
        val setup = JSONObject().apply {
            put("setup", JSONObject().apply {
                put("model", activeModel)
                put("system_instruction", JSONObject().apply {
                    put("parts", JSONArray().put(JSONObject().put("text", effectivePrompt)))
                })
                put("generation_config", JSONObject().apply {
                    put("response_modalities", JSONArray().put("AUDIO"))
                    put("speech_config", JSONObject().apply {
                        put("voice_config", JSONObject().apply {
                            put("prebuilt_voice_config", JSONObject().apply {
                                put("voice_name", voiceName)
                            })
                        })
                    })
                    put("temperature", 0.75)
                    // Minimize thinking delay for instant voice turnarounds:
                    // Gemini 3.x uses thinking_level="minimal", 2.5 uses thinking_budget=0.
                    ThinkingConfigPolicy.buildThinkingConfigJson(thinkingMode)?.let { thinkingJson ->
                        put("thinking_config", thinkingJson)
                    }
                })
                if (includeRealtimeInputConfig) {
                    put("realtime_input_config", JSONObject().apply {
                        put("automatic_activity_detection", JSONObject().apply {
                            put("disabled", false)
                            put("start_of_speech_sensitivity", "START_SENSITIVITY_HIGH")
                            put("end_of_speech_sensitivity", "END_SENSITIVITY_HIGH")
                            put("prefix_padding_ms", 60)
                            // Above client 320ms VAD + snapshot compression so client flushes fresh Screen Share
                            // frame strictly BEFORE server VAD or audioStreamEnd triggers reply generation.
                            put("silence_duration_ms", 560)
                        })
                    })
                }
                put("tools", JSONArray().put(JSONObject().apply {
                    put("functionDeclarations", JSONArray().apply {
                        // 1. open_app
                        put(JSONObject().apply {
                            put("name", "open_app")
                            put("description", "Opens an app installed on the user's phone, e.g. YouTube, WhatsApp, Camera, Settings. If multiple instances exist, app_number specifies 1 or 2.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("app_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The name of the app to open (e.g. \"YouTube\", \"WhatsApp\", \"Instagram\").")
                                    })
                                    put("app_number", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Optional 1-based index (1 or 2) when opening a dual/cloned app instance.")
                                    })
                                    put("play_store_query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional app name or package ID when opening Play Store to install or search for a specific app directly via market:// deep link (e.g. 'Spotify', 'WhatsApp').")
                                    })
                                })
                                put("required", JSONArray().put("app_name"))
                            })
                        })

                        // 2. open_website
                        put(JSONObject().apply {
                            put("name", "open_website")
                            put("description", "Opens one or more websites/URLs in Google Chrome in separate tabs. Use whenever the user asks to open a website, visit a URL, or open multiple websites/URLs in different tabs (e.g. \"open github.com and names21st.dev in different tabs\", \"open website google.com\", \"open vercel.com\").")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("urls", JSONObject().apply {
                                        put("type", "ARRAY")
                                        put("description", "Array of website URLs or domain names to open, each in its own tab (e.g. [\"github.com\", \"names21st.dev\"]).")
                                        put("items", JSONObject().apply { put("type", "STRING") })
                                    })
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional string containing the website URL(s) or query.")
                                    })
                                })
                            })
                        })

                        // 3. search_in_chrome
                        put(JSONObject().apply {
                            put("name", "search_in_chrome")
                            put("description", "Opens Google Chrome and searches for a topic/question, or opens a website URL in a tab (e.g. \"search xyz in Chrome\", \"google xyz\").")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Query or topic to search in Google Chrome, or website URL.")
                                    })
                                })
                                put("required", JSONArray().put("query"))
                            })
                        })

                        // 4. search_and_play_youtube
                        put(JSONObject().apply {
                            put("name", "search_and_play_youtube")
                            put("description", "Searches YouTube and IMMEDIATELY OPENS AND PLAYS the requested video or song. Use whenever the user directly commands you to PLAY a video or song (e.g. \"play Tum Hi Ho\", \"play Believer on YouTube\", \"play XYZ song or youtube\", \"YouTube pe Arijit Singh chalao\", \"Jarvis video play karo\"). CRITICAL RULE: If the user says 'play', ALWAYS use search_and_play_youtube, NEVER use search_youtube. STRICT PROHIBITION: NEVER use this tool when the user is casually conversing or humming without an explicit play command.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "What video/song to search for and immediately play, e.g. \"Tum Hi Ho Arijit Singh\".")
                                    })
                                })
                                put("required", JSONArray().put("query"))
                            })
                        })

                        // 5. search_youtube
                        put(JSONObject().apply {
                            put("name", "search_youtube")
                            put("description", "Opens YouTube and searches for a topic/query, displaying the SEARCH RESULTS SCREEN ONLY WITHOUT auto-playing or tapping any video. Use ONLY when the user explicitly asks to SEARCH on YouTube without asking to play (e.g. \"search this on YouTube\", \"YouTube pe search karo xyz\", \"search Python tutorial on YouTube\"). NEVER use this tool when the user says to play a video or song.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The query/topic to search on YouTube, e.g. \"Python tutorial\", \"latest news\".")
                                    })
                                })
                                put("required", JSONArray().put("query"))
                            })
                        })

                        // 6. youtube_accessibility_action
                        put(JSONObject().apply {
                            put("name", "youtube_accessibility_action")
                            put("description", "Performs an in-app YouTube action using accessibility: skipping an ad ('skip_ad'), liking the video ('like'), subscribing to the channel ('subscribe'), opening the channel ('open_channel'), or toggling fullscreen ('fullscreen').")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("enum", JSONArray().apply {
                                            put("skip_ad"); put("like"); put("subscribe"); put("open_channel"); put("fullscreen"); put("click_first")
                                        })
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })

                        // 7. media_playback_control
                        put(JSONObject().apply {
                            put("name", "media_playback_control")
                            put("description", "Controls whatever video/audio is currently playing (e.g. YouTube): play, pause, next, previous, stop.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("enum", JSONArray().apply {
                                            put("play"); put("pause"); put("next"); put("previous"); put("stop")
                                        })
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })

                        // 8. send_whatsapp_message
                        put(JSONObject().apply {
                            put("name", "send_whatsapp_message")
                            put("description", "Opens WhatsApp and queues sending a text to a named contact (e.g. \"message Rahul that I will be late\"). The tool response distinguishes opening/queuing from a verified send; inspect the current chat before claiming the message was sent. If 2 WhatsApp apps exist and app_number is not specified, ask the user which one.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("recipient_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Name of the contact as spoken by the user (e.g. \"Rahul\", \"Priya\", \"Dad\").")
                                    })
                                    put("message", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The text message content to send to the recipient.")
                                    })
                                    put("app_number", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Optional 1-based index (1 or 2) if dual WhatsApp is installed.")
                                    })
                                    put("confirmed", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True if user already confirmed sending.")
                                    })
                                })
                                put("required", JSONArray().apply { put("recipient_name"); put("message") })
                            })
                        })

                        // 9. whatsapp_call
                        put(JSONObject().apply {
                            put("name", "whatsapp_call")
                            put("description", "Initiates a WhatsApp voice call or WhatsApp video call to a contact (e.g. \"WhatsApp call Mom\", \"WhatsApp video call Rahul\").")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("recipient_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Name of the contact to call as spoken by the user.")
                                    })
                                    put("call_type", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "\"voice\" for voice call or \"video\" for video call.")
                                    })
                                    put("app_number", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Optional 1-based index (1 or 2) if dual WhatsApp is installed.")
                                    })
                                    put("confirmed", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True if user already confirmed calling.")
                                    })
                                })
                                put("required", JSONArray().apply { put("recipient_name"); put("call_type") })
                            })
                        })

                        // 10. call_contact
                        put(JSONObject().apply {
                            put("name", "call_contact")
                            put("description", "Places a standard phone call to a saved contact by spoken name, e.g. \"call mom\", \"call Rahul\", \"phone Dad\".")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("contact_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The contact's name as the user said it, e.g. \"mom\", \"Rahul\".")
                                    })
                                })
                                put("required", JSONArray().put("contact_name"))
                            })
                        })

                        // 11. set_volume
                        put(JSONObject().apply {
                            put("name", "set_volume")
                            put("description", "Adjusts media volume on device. Supports relative commands ('increase', 'decrease') or exact level ('set').")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Action to perform: 'increase', 'decrease', or 'set'.")
                                    })
                                    put("percentage", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Target percentage level from 0 to 100 if specified.")
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })

                        // 12. set_brightness
                        put(JSONObject().apply {
                            put("name", "set_brightness")
                            put("description", "Adjusts screen brightness on device. Supports relative commands ('increase', 'decrease') or exact level ('set').")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Action to perform: 'increase', 'decrease', or 'set'.")
                                    })
                                    put("percentage", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Target percentage level from 0 to 100 if specified.")
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })

                        // 13. builtin_chrome_search
                        put(JSONObject().apply {
                            put("name", "builtin_chrome_search")
                            put("description", "FAST live web search ONLY for breaking news, live weather, scores, or current prices. NEVER use this for language meanings, Japanese/Bengali/English vocabulary, translations, or general knowledge you already know. Performs ultra-fast background web search for time-sensitive live web facts (today's news, weather, live scores, current prices, breaking events) OR when verifying an uncertain Study/MCQ option, Kanji reading, or grammar nuance. Avoid searching for simple definitions or clear screen text you are already certain of.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Focused short search query for live real-time web lookup.")
                                    })
                                })
                                put("required", JSONArray().put("query"))
                            })
                        })

                        // 14. go_to_background
                        put(JSONObject().apply {
                            put("name", "go_to_background")
                            put("description", "Sends JARVIS to the background, minimizes JARVIS, closes overlays immediately, and enters standby wake-word listening. Call immediately when the user clearly tells JARVIS to sleep, minimize, hang up, or go to background (e.g. 'go to background', 'minimize', 'sleep', 'hang up', 'ব্যাকগ্রাউন্ডে চলে যাও', 'মিনিমাইজ হও', 'স্লিপ করো', 'হ্যাং আপ', 'বন্ধ হও'). Do NOT use this to close a third-party app like YouTube or Chrome — use close_app for closing other apps.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject())
                            })
                        })

                        // 14b. close_app
                        put(JSONObject().apply {
                            put("name", "close_app")
                            put("description", "Actually closes/removes a third-party app (or all minimized apps with app_name='all') from Android's Recents / minimized list by opening Recents, swiping the app card away, and returning Home. Use whenever the user asks to close, kill, or remove an app from minimized/recents (e.g., 'YouTube বন্ধ করো', 'close Chrome from recents', 'মিনিমাইজ থেকে সব অ্যাপ বন্ধ করো').")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("app_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Name of the app to close from Recents (e.g., 'YouTube', 'Chrome', 'Instagram'), or 'all' to clear all recent apps.")
                                    })
                                })
                                put("required", JSONArray().put("app_name"))
                            })
                        })

                        // 15. set_flashlight
                        put(JSONObject().apply {
                            put("name", "set_flashlight")
                            put("description", "Turns the phone's torch or flashlight on or off. ALWAYS call this tool unconditionally whenever the user commands to turn on, enable, turn off, or disable the torch/flashlight (e.g. \"turn on flash lite\", \"turn on flashlight\", \"turn off flashlight\", \"torch on\", \"torch off\", \"torch chalu karo\", \"torch band karo\"). NEVER claim it is already on or off without calling this tool.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("enabled", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True to turn on the torch/flashlight, false to turn it off.")
                                    })
                                })
                                put("required", JSONArray().put("enabled"))
                            })
                        })

                        // 16. click_ui_element
                        put(JSONObject().apply {
                            put("name", "click_ui_element")
                            put("description", "Clicks or toggles a specific leaf UI button, switch, link, icon, tab, or list item accurately. Prefer a unique current element_id or target_name. When Screen Share is active, normalized coordinates x/y (0-1000) may be used for a clearly visible unlabeled target; the tool verifies bounds and checks UI state transition. Never repeat blind taps or stop mid-goal.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("target_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Label, text, icon name, or description of the UI element to click (e.g., 'Generate', 'Arrow', 'Video', 'Search', 'Install').")
                                    })
                                    put("x", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Normalized X coordinate (0-1000) of the visual center of the element on screen.")
                                    })
                                    put("y", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Normalized Y coordinate (0-1000) of the visual center of the element on screen.")
                                    })
                                    put("element_id", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Optional 1-based element ID if known from current screen state summary.")
                                    })
                                    put("is_toggle", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True if flipping a toggle switch or checkbox.")
                                    })
                                    put("description", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Additional visual context.")
                                    })
                                })
                                put("required", JSONArray().put("target_name"))
                            })
                        })

                        // 17. type_text
                        put(JSONObject().apply {
                            put("name", "type_text")
                            put("description", "Types, edits, or appends COMPLETE 100% VERBATIM text into an input box and verifies read-back. Keep submit=false unless the user explicitly instructed to send/submit/search right after typing. Supports append_mode=true (previous + new text) and replace_target (edit an existing substring inside the box).")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("text", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The COMPLETE, 100% VERBATIM text to type or replacement snippet. NEVER summarize, truncate, or drop earlier sentences.")
                                    })
                                    put("x", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Normalized X coordinate (0-1000) of the text box center on screen.")
                                    })
                                    put("y", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Normalized Y coordinate (0-1000) of the text box center on screen.")
                                    })
                                    put("target_input_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional name or hint of the input field (e.g., 'What do you want to create', 'Search', 'Message').")
                                    })
                                    put("submit", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "Default FALSE. Set true ONLY when user explicitly commands to send/submit/search/press enter. NEVER set true if user only asked to type, write, edit, or append text.")
                                    })
                                    put("append_mode", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "Set true to preserve existing text in the input box and append/combine new text cleanly after it (previous + new).")
                                    })
                                    put("replace_target", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional exact substring currently inside the input box to edit/replace without erasing surrounding text.")
                                    })
                                })
                                put("required", JSONArray().put("text"))
                            })
                        })

                        // 18. scroll_screen
                        put(JSONObject().apply {
                            put("name", "scroll_screen")
                            put("description", "Scrolls the active screen in a given direction to reveal elements that are offscreen. Supports gentle line-by-line scrolling for inspecting photos and lists.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("direction", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Direction to scroll: 'down', 'up', 'left', or 'right'.")
                                    })
                                    put("distance", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional scroll distance: 'small' (gentle line-by-line scroll, moves 1-2 rows at a time with zero fling, mandatory for browsing photos and documents), 'medium' (half screen), or 'large' (full page). Defaults to 'small'.")
                                    })
                                })
                                put("required", JSONArray().put("direction"))
                            })
                        })

                        // 19. press_key
                        put(JSONObject().apply {
                            put("name", "press_key")
                            put("description", "Executes system-level navigation gestures: 'back', 'home', or 'recents'.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("key", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The system action: 'back', 'home', or 'recents'.")
                                    })
                                })
                                put("required", JSONArray().put("key"))
                            })
                        })

                        // 20. task_completed
                        put(JSONObject().apply {
                            put("name", "task_completed")
                            put("description", "Call this tool only after the user's requested task is visibly confirmed complete. Do not call it right after typing into a search bar; when searching for a chat or file, first open the matching result and verify the resulting screen.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("summary", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Brief summary of what was completed (e.g., 'Opened Bharat's chat on Telegram.').")
                                    })
                                })
                                put("required", JSONArray().put("summary"))
                            })
                        })

                        // 21. inspect_screen
                        put(JSONObject().apply {
                            put("name", "inspect_screen")
                            put("description", "Pushes a fresh high-clarity visual screen snapshot when Screen Share is active and returns accessible UI elements when Accessibility is enabled. For pure reading, explaining, or teaching from an active Screen Share, this works 100% visually WITHOUT needing Accessibility permission. Do not use for unrelated conversation.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject())
                            })
                        })

                        // 22. create_motion_video
                        put(JSONObject().apply {
                            put("name", "create_motion_video")
                            put("description", "Creates a complete motion video autonomously using Jarvis's 100% free, local, open-source Motion Video Engine. Parameters: topic (string), script (optional string), duration_seconds (optional int, default 90), language (optional string). NEVER uses paid tools or redirects to Google Flow. 100% free and automated.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("topic", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Topic or title of the motion video to create.")
                                    })
                                    put("script", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional voiceover script or talking points.")
                                    })
                                    put("duration_seconds", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Target duration in seconds (e.g. 60, 90, 180).")
                                    })
                                    put("language", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Language code or name ('bn' for Bengali, 'en' for English).")
                                    })
                                })
                                put("required", JSONArray().put("topic"))
                            })
                        })

                        // 23. download_and_install_apk
                        put(JSONObject().apply {
                            put("name", "download_and_install_apk")
                            put("description", "Autonomously searches, downloads, and installs an APK file from direct free sources (e.g. GitHub Releases, F-Droid, APKMirror, APKPure) without requiring Google Play Store. Bypasses intermediate landing pages and countdown ads.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("app_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The name of the app or package to download as APK.")
                                    })
                                })
                                put("required", JSONArray().put("app_name"))
                            })
                        })

                        // 24. create_website_and_marketing
                        put(JSONObject().apply {
                            put("name", "create_website_and_marketing")
                            put("description", "Generates a complete modern responsive website (HTML/CSS/JS) and a comprehensive multi-channel digital marketing campaign (SEO, viral social media posts, promotional video scripts, ad copy).")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("topic", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Topic, business name, or purpose of the website.")
                                    })
                                    put("category", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional category: 'agency', 'portfolio', 'video', 'ecommerce', or 'saas'.")
                                    })
                                })
                                put("required", JSONArray().put("topic"))
                            })
                        })

                        // 25. set_autonomous_mode
                        put(JSONObject().apply {
                            put("name", "set_autonomous_mode")
                            put("description", "Enables or disables Uninterrupted Autonomous Execution Mode ('জিজ্ঞেস করার দরকার নেই তুমিই করে ফেলো' / 'Do it without asking'). When enabled, JARVIS never stops to ask repetitive questions or approval between steps and executes the entire task end-to-end automatically.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("enabled", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True to enable zero-interruption execution, false to disable.")
                                    })
                                })
                                put("required", JSONArray().put("enabled"))
                            })
                        })

                        // 26. fix_video_error
                        put(JSONObject().apply {
                            put("name", "fix_video_error")
                            put("description", "Inspects the latest saved Motion Studio video generation error or 8% stall diagnostic log, automatically fixes broken OpenRouter model selection or long prompt parsing issues, enables local resilient fallback, and immediately retries video creation.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("notes", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional user description of the error or pasted diagnostic text.")
                                    })
                                })
                            })
                        })

                        // 27. multi_touch_gesture
                        put(JSONObject().apply {
                            put("name", "multi_touch_gesture")
                            put("description", "Executes an intelligent accessibility-grounded multi-touch or rapid multi-target action batch. Always inspects the live UI tree first and never taps blindly. Use 'targets' for multi-item screens/lists (e.g. toggling multiple switches, granting 'Allow' on specific permissions while picking 'Not allow' on others, or batch-selecting visible list items) OR use 'fingers' with normalized 0-1000 coordinates for simultaneous/staggered multi-finger taps, pinches, holds, or real-time multi-button gaming gestures.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("targets", JSONObject().apply {
                                        put("type", "ARRAY")
                                        put("description", "List of UI items/rows to act upon rapidly after grounding in accessibility tree.")
                                        put("items", JSONObject().apply {
                                            put("type", "OBJECT")
                                            put("properties", JSONObject().apply {
                                                put("target_name", JSONObject().apply {
                                                    put("type", "STRING")
                                                    put("description", "Row title, item label, or control text to locate.")
                                                })
                                                put("action_button", JSONObject().apply {
                                                    put("type", "STRING")
                                                    put("description", "Optional sub-action button inside that row or dialog, e.g. 'Allow', 'While using the app', 'Not allow', 'Deny', 'Enable'.")
                                                })
                                                put("is_toggle", JSONObject().apply {
                                                    put("type", "BOOLEAN")
                                                    put("description", "True when flipping a switch or checkbox on that row.")
                                                })
                                                put("element_id", JSONObject().apply {
                                                    put("type", "INTEGER")
                                                    put("description", "Optional 1-based element_id from current_screen_elements.")
                                                })
                                            })
                                            put("required", JSONArray().put("target_name"))
                                        })
                                    })
                                    put("fingers", JSONObject().apply {
                                        put("type", "ARRAY")
                                        put("description", "Direct simultaneous/staggered finger strokes using normalized 0-1000 coordinates (up to 10 fingers for gaming, pinch, or custom multi-touch).")
                                        put("items", JSONObject().apply {
                                            put("type", "OBJECT")
                                            put("properties", JSONObject().apply {
                                                put("start_x", JSONObject().apply {
                                                    put("type", "INTEGER")
                                                    put("description", "Start X coordinate (0-1000).")
                                                })
                                                put("start_y", JSONObject().apply {
                                                    put("type", "INTEGER")
                                                    put("description", "Start Y coordinate (0-1000).")
                                                })
                                                put("end_x", JSONObject().apply {
                                                    put("type", "INTEGER")
                                                    put("description", "Optional end X coordinate (0-1000) for swipe/drag.")
                                                })
                                                put("end_y", JSONObject().apply {
                                                    put("type", "INTEGER")
                                                    put("description", "Optional end Y coordinate (0-1000) for swipe/drag.")
                                                })
                                                put("duration_ms", JSONObject().apply {
                                                    put("type", "INTEGER")
                                                    put("description", "Stroke hold/slide duration in milliseconds (default 70ms).")
                                                })
                                                put("start_delay_ms", JSONObject().apply {
                                                    put("type", "INTEGER")
                                                    put("description", "Optional start offset in milliseconds for staggered strokes.")
                                                })
                                                put("label", JSONObject().apply {
                                                    put("type", "STRING")
                                                    put("description", "Optional human label for the finger action (e.g., 'Jump', 'Fire').")
                                                })
                                            })
                                            put("required", JSONArray().put("start_x").put("start_y"))
                                        })
                                    })
                                    put("mode", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional execution mode: 'auto' (intelligent choice), 'simultaneous', 'staggered', or 'sequential'.")
                                    })
                                })
                            })
                        })

                        // 28. list_downloadable_apps
                        put(JSONObject().apply {
                            put("name", "list_downloadable_apps")
                            put("description", "Returns the list of apps available for fast direct APK download & 1-tap install without Play Store. Call whenever the user asks which apps can be downloaded ('কোন কোন অ্যাপ নামানো যাবে', 'what apps can you install'). IMPORTANT: Speak ONLY app names cleanly; NEVER mention URLs or source names.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject())
                            })
                        })

                        // 29. uninstall_app
                        put(JSONObject().apply {
                            put("name", "uninstall_app")
                            put("description", "Immediately opens the fast 1-tap system uninstall confirmation dialog for an installed app (without slowly opening Settings -> Apps -> Search).")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("app_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "The spoken name or package of the app to uninstall (e.g., 'Telegram', 'CapCut', 'WhatsApp').")
                                    })
                                })
                                put("required", JSONArray().put("app_name"))
                            })
                        })

                        // 30. open_accessibility_popup
                        put(JSONObject().apply {
                            put("name", "open_accessibility_popup")
                            put("description", "Opens the JARVIS Accessibility consent popup or Accessibility Settings directly and starts live auto-detection so once enabled it confirms aloud and resumes the waiting task automatically.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("reason", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Short task description needing accessibility automation.")
                                    })
                                    put("open_settings_directly", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True to open Android Accessibility Settings directly; false to show guided consent popup first.")
                                    })
                                })
                            })
                        })

                        // 31. messenger_action
                        put(JSONObject().apply {
                            put("name", "messenger_action")
                            put("description", "Smart Direct Director for Facebook Messenger (com.facebook.orca) and Messenger floating Chat Heads. Automatically checks floating chat-head bubbles/windows first, opens home-screen chats directly (falling back to search only if not visible), verifies recipient directly from the chat header without opening Profile, and executes: 'open_home' (launch Messenger Home/Chat List ONLY and stop there when no recipient/message is requested), 'open_chat', 'send_message', 'reply_message' (swipe-to-reply), 'play_voice_message', 'audio_call', or 'video_call'.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("enum", JSONArray().apply {
                                            put("open_home"); put("open_chat"); put("send_message"); put("reply_message"); put("play_voice_message"); put("audio_call"); put("video_call"); put("unsend_message")
                                        })
                                        put("description", "The Messenger action to execute. Use 'open_home' when user only wants Messenger opened without entering/messaging a chat.")
                                    })
                                    put("target_name", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Friend/contact name in Messenger (optional if already inside their open chat or floating chat head).")
                                    })
                                    put("message", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Exact message text to send or reply with (required for 'send_message' and 'reply_message').")
                                    })
                                    put("target_message_snippet", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional snippet or sender cue for 'reply_message' or 'play_voice_message' when targeting a specific bubble.")
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })

                        // 32. show_quiz (Module 4 Quiz & Explanation State Machine)
                        put(JSONObject().apply {
                            put("name", "show_quiz")
                            put("description", "Proactively launches or controls interactive quizzes and continuous step-by-step explanations (order: vocabulary -> meaning -> grammar -> example) with Pause/Resume/Stop/Skip/Repeat.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("control", JSONObject().apply {
                                        put("type", "STRING")
                                        put("enum", JSONArray().apply {
                                            put("start"); put("pause"); put("resume"); put("stop"); put("skip"); put("repeat")
                                        })
                                    })
                                    put("mode", JSONObject().apply {
                                        put("type", "STRING")
                                        put("enum", JSONArray().apply { put("single"); put("continuous") })
                                    })
                                    put("items", JSONObject().apply {
                                        put("type", "ARRAY")
                                        put("items", JSONObject().apply {
                                            put("type", "OBJECT")
                                            put("properties", JSONObject().apply {
                                                put("id", JSONObject().apply { put("type", "STRING") })
                                                put("prompt", JSONObject().apply { put("type", "STRING") })
                                                put("target_id", JSONObject().apply { put("type", "STRING") })
                                                put("vocabulary_note", JSONObject().apply { put("type", "STRING") })
                                                put("meaning_note", JSONObject().apply { put("type", "STRING") })
                                                put("grammar_note", JSONObject().apply { put("type", "STRING") })
                                                put("example_note", JSONObject().apply { put("type", "STRING") })
                                                put("options", JSONObject().apply {
                                                    put("type", "ARRAY")
                                                    put("items", JSONObject().apply {
                                                        put("type", "OBJECT")
                                                        put("properties", JSONObject().apply {
                                                            put("id", JSONObject().apply { put("type", "STRING") })
                                                            put("text", JSONObject().apply { put("type", "STRING") })
                                                            put("is_correct", JSONObject().apply { put("type", "BOOLEAN") })
                                                            put("wrong_reason", JSONObject().apply { put("type", "STRING") })
                                                        })
                                                        put("required", JSONArray().apply { put("text"); put("is_correct") })
                                                    })
                                                })
                                            })
                                            put("required", JSONArray().put("prompt"))
                                        })
                                    })
                                })
                            })
                        })

                        // 35. camera_control (Module 6 Vision Camera open/close/capture)
                        put(JSONObject().apply {
                            put("name", "camera_control")
                            put("description", "Opens, closes, or captures a high-res frame in JARVIS's Vision Camera for real-world page reading, homework/math solving, word/digit inspection, or tiny object localization.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("enum", JSONArray().apply { put("open"); put("close"); put("capture") })
                                    })
                                    put("focus_hint", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional study/detection focus hint (e.g. 'solve problem 3' or 'mark 5 fingertips')")
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })

                        // 36. vision_mark (Module 6 Adaptive Morphing Camera Marks)
                        put(JSONObject().apply {
                            put("name", "vision_mark")
                            put("description", "Draws object-aware adaptive transparent shapes directly onto ONLY genuinely visible targets at normalized 0.0..1.0 coordinates on live Vision Camera preview. Default ALL mode marks everything clearly visible simultaneously: tight polygon contour + pose skeleton landmarks (nose, shoulders, elbows, wrists, hips) for person, polygon + finger joints for hand, capsule (+ angle_deg) for elongated items (pen, pencil, spoon, ruler), compact rounded_rect with short 1-2 word label for general objects, dot_with_ring for fingertips/tiny points, circle for words/digits, and line_highlight for text lines. STRICT ZERO-HALLUCINATION: If the frame is an empty wall, blank desk, or nothing is clearly visible, pass marks=[] and explain honestly—NEVER guess or draw phantom marks! When the user draws a yellow circle or asks about a specific spoken item, prioritize that exact target. Supports correction_of_id self-correction. NEVER draws a tether line from the orb.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("replace", JSONObject().apply { put("type", "BOOLEAN"); put("description", "Replace previous camera marks (default true; use false when updating via correction_of_id)") })
                                    put("summary", JSONObject().apply { put("type", "STRING"); put("description", "Concise summary of detected scene/solution in user language") })
                                    put("marks", JSONObject().apply {
                                        put("type", "ARRAY")
                                        put("items", JSONObject().apply {
                                            put("type", "OBJECT")
                                            put("properties", JSONObject().apply {
                                                put("id", JSONObject().apply { put("type", "STRING") })
                                                put("label", JSONObject().apply { put("type", "STRING") })
                                                put("category", JSONObject().apply { put("type", "STRING") })
                                                put("confidence", JSONObject().apply { put("type", "NUMBER") })
                                                put("type", JSONObject().apply {
                                                    put("type", "STRING")
                                                    put("enum", JSONArray().apply {
                                                        put("hand"); put("person"); put("finger_tip"); put("small_object"); put("elongated_object"); put("book"); put("table")
                                                        put("object_box"); put("page_number"); put("line"); put("word"); put("digit"); put("math_expression")
                                                    })
                                                })
                                                put("shape", JSONObject().apply {
                                                    put("type", "STRING")
                                                    put("enum", JSONArray().apply {
                                                        put("dot_with_ring"); put("rounded_rect"); put("circle"); put("line_highlight"); put("capsule"); put("polygon")
                                                    })
                                                })
                                                put("angle_deg", JSONObject().apply { put("type", "NUMBER"); put("description", "Axis orientation in degrees for capsule") })
                                                put("points", JSONObject().apply {
                                                    put("type", "ARRAY")
                                                    put("description", "Normalized 0.0..1.0 contour vertices [{x, y}] for polygon/book contour")
                                                    put("items", JSONObject().apply {
                                                        put("type", "OBJECT")
                                                        put("properties", JSONObject().apply {
                                                            put("x", JSONObject().apply { put("type", "NUMBER") })
                                                            put("y", JSONObject().apply { put("type", "NUMBER") })
                                                        })
                                                    })
                                                })
                                                put("landmarks", JSONObject().apply {
                                                    put("type", "ARRAY")
                                                    put("description", "Optional normalized 0.0..1.0 skeleton landmarks [{name, x, y}] for hands/fingers/people")
                                                    put("items", JSONObject().apply {
                                                        put("type", "OBJECT")
                                                        put("properties", JSONObject().apply {
                                                            put("name", JSONObject().apply { put("type", "STRING") })
                                                            put("x", JSONObject().apply { put("type", "NUMBER") })
                                                            put("y", JSONObject().apply { put("type", "NUMBER") })
                                                        })
                                                    })
                                                })
                                                put("correction_of_id", JSONObject().apply { put("type", "STRING"); put("description", "Optional ID of an earlier misplaced mark being corrected") })
                                                put("left", JSONObject().apply { put("type", "NUMBER"); put("description", "Normalized 0.0..1.0 left") })
                                                put("top", JSONObject().apply { put("type", "NUMBER"); put("description", "Normalized 0.0..1.0 top") })
                                                put("right", JSONObject().apply { put("type", "NUMBER"); put("description", "Normalized 0.0..1.0 right") })
                                                put("bottom", JSONObject().apply { put("type", "NUMBER"); put("description", "Normalized 0.0..1.0 bottom") })
                                            })
                                            put("required", JSONArray().apply { put("type"); put("left"); put("top"); put("right"); put("bottom") })
                                        })
                                    })
                                    put("math_steps", JSONObject().apply {
                                        put("type", "ARRAY")
                                        put("items", JSONObject().apply {
                                            put("type", "OBJECT")
                                            put("properties", JSONObject().apply {
                                                put("step", JSONObject().apply { put("type", "INTEGER") })
                                                put("expression", JSONObject().apply { put("type", "STRING") })
                                                put("explanation", JSONObject().apply { put("type", "STRING") })
                                            })
                                        })
                                    })
                                })
                                put("required", JSONArray().put("marks"))
                            })
                        })

                        // 33. download_facebook_data
                        put(JSONObject().apply {
                            put("name", "download_facebook_data")
                            put("description", "Automates downloading the user's Facebook account information archive (Menu -> Settings & privacy -> Settings -> Accounts Center -> Your information and permissions -> Download your information) using the saved identity in Settings -> Facebook & Social Media Data. Detects if Chrome opens with a different logged-in Facebook account and pauses to ask user confirmation before logging out or switching.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("stage", JSONObject().apply {
                                        put("type", "STRING")
                                        put("enum", JSONArray().apply {
                                            put("start"); put("check_screen"); put("confirm_chrome_switch")
                                        })
                                        put("description", "Current workflow stage: 'start' to begin/launch Facebook, 'check_screen' to inspect active Chrome/Facebook state, 'confirm_chrome_switch' after user confirms switching Chrome's logged-in Facebook account.")
                                    })
                                    put("confirmed_chrome_switch", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True only after the user explicitly confirmed logging out of Chrome's other Facebook account to switch to their main account.")
                                    })
                                })
                            })
                        })

                        // 37. save_memory
                        put(JSONObject().apply {
                            put("name", "save_memory")
                            put("description", "Saves an important user preference, personal fact, or routine permanently into JARVIS Memory Core.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("content", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Exact fact or preference to remember.")
                                    })
                                })
                                put("required", JSONArray().put("content"))
                            })
                        })

                        // 38. recall_memories
                        put(JSONObject().apply {
                            put("name", "recall_memories")
                            put("description", "Instantly recalls saved facts and matching past conversation topics from warm memory (<10ms). Call IMMEDIATELY whenever the user asks about something discussed earlier or saved in memory without stalling.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("query", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional topic/keyword to search in earlier conversations and memory.")
                                    })
                                })
                            })
                        })

                        // 39. unsend_last_message
                        put(JSONObject().apply {
                            put("name", "unsend_last_message")
                            put("description", "Unsends or deletes for everyone the most recently sent message on Messenger or WhatsApp using the recent sent message ledger and on-screen bubble lookup.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("target_contact", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional contact name if specified; otherwise uses the latest sent message ledger.")
                                    })
                                    put("platform", JSONObject().apply {
                                        put("type", "STRING")
                                        put("enum", JSONArray().apply { put("whatsapp"); put("messenger") })
                                        put("description", "Optional messaging platform override.")
                                    })
                                    put("for_everyone", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "True to unsend / delete for everyone (default true).")
                                    })
                                })
                            })
                        })

                        // 40. resume_paused_task
                        put(JSONObject().apply {
                            put("name", "resume_paused_task")
                            put("description", "Explicitly resumes the paused background/cross-app task from the task stack ONLY when the user explicitly asks to resume or continue it.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("hint", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional user instruction or context for resuming.")
                                    })
                                })
                            })
                        })

                        // 41. adjust_jarvis_setting
                        put(JSONObject().apply {
                            put("name", "adjust_jarvis_setting")
                            put("description", "Directly adjusts JARVIS's own settings or opens a JARVIS screen (Home, Settings, Diagnostics, Offline AI Hub, Wake Word Diagnostics) hands-free.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("setting_key", JSONObject().apply {
                                        put("type", "STRING")
                                        put("enum", JSONArray().apply {
                                            put("voice_diag_retention_days"); put("living_orb_overlay"); put("dynamic_island")
                                            put("silent_execution"); put("step_by_step_status"); put("mic_muted")
                                            put("edge_lighting"); put("auto_ad_skip"); put("autonomous_mode")
                                        })
                                        put("description", "JARVIS internal setting key to update.")
                                    })
                                    put("value", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "New setting value ('true'/'false', or '3'/'7' for voice_diag_retention_days).")
                                    })
                                    put("open_panel", JSONObject().apply {
                                        put("type", "STRING")
                                        put("enum", JSONArray().apply {
                                            put("home"); put("settings"); put("diagnostics"); put("offline_hub"); put("wake_word")
                                        })
                                        put("description", "Optional JARVIS screen/panel to open.")
                                    })
                                })
                            })
                        })

                        // read_notifications
                        put(JSONObject().apply {
                            put("name", "read_notifications")
                            put("description", "Reads active status-bar notifications on the user's phone (app name, title, message text, actions, reply capability). Use whenever the user asks what notifications they have, who messaged them, or to read recent alerts.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("filter", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional app name or sender/keyword filter (e.g. 'WhatsApp', 'Messenger', 'Gmail'). Leave empty for all recent notifications.")
                                    })
                                    put("limit", JSONObject().apply {
                                        put("type", "INTEGER")
                                        put("description", "Max notifications to return (default 10).")
                                    })
                                })
                            })
                        })

                        // control_notification
                        put(JSONObject().apply {
                            put("name", "control_notification")
                            put("description", "Controls an active phone notification: dismiss/clear one or all notifications, reply inline to a message notification, open a notification, or trigger a notification action button (e.g. Mark as read).")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("action", JSONObject().apply {
                                        put("type", "STRING")
                                        put("enum", JSONArray().apply {
                                            put("dismiss"); put("dismiss_all"); put("reply"); put("open"); put("trigger_action")
                                        })
                                        put("description", "Action to perform on the notification.")
                                    })
                                    put("key", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Optional exact notification key returned by read_notifications.")
                                    })
                                    put("filter", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "App name or sender/title keyword to match the target notification (e.g. 'WhatsApp', 'Rahim').")
                                    })
                                    put("reply_text", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Reply message text when action is 'reply'.")
                                    })
                                    put("button_title", JSONObject().apply {
                                        put("type", "STRING")
                                        put("description", "Notification action button title when action is 'trigger_action' (e.g. 'Mark as read').")
                                    })
                                })
                                put("required", JSONArray().put("action"))
                            })
                        })

                        // get_captured_study_pages
                        put(JSONObject().apply {
                            put("name", "get_captured_study_pages")
                            put("description", "Retrieves text, vocabulary lists, and summaries from book/vocabulary pages recently shown in Vision Camera—even after Vision Camera has been closed. Use whenever the user says 'ask me these', 'quiz me', 'egola ask koro', or asks questions about pages they just showed.")
                            put("parameters", JSONObject().apply {
                                put("type", "OBJECT")
                                put("properties", JSONObject().apply {
                                    put("clear_after_read", JSONObject().apply {
                                        put("type", "BOOLEAN")
                                        put("description", "Optional. Keep false while quizzing; set true only if user asks to reset/forget captured pages.")
                                    })
                                })
                            })
                        })

                    })
                }))
            })
        }
        val json = setup.toString()
        Log.d(TAG, "Sending BidiSetup payload to Gemini Live with tools")
        ws.send(json)
    }

    private fun handleIncomingMessage(jsonText: String) {
        try {
            val json = JSONObject(jsonText)

            // Check if server returned an error payload
            if (json.has("error")) {
                val errObj = json.optJSONObject("error")
                val errMsg = errObj?.optString("message", "") ?: json.optString("error", "Unknown error")
                val errCode = errObj?.optInt("code", 0) ?: 0
                Log.e(TAG, "Server returned error: code=$errCode, message=$errMsg")
                val isApiKey = errMsg.contains("API_KEY_INVALID", ignoreCase = true) ||
                               errMsg.contains("API key not valid", ignoreCase = true) ||
                               errCode == 400 || errCode == 403
                val isQuota = errMsg.contains("RESOURCE_EXHAUSTED", ignoreCase = true) ||
                              errMsg.contains("quota", ignoreCase = true) ||
                              errCode == 429
                if (isApiKey) {
                    if (listener.onInvalidApiKey(apiKey, errMsg)) {
                        listener.onConnectionStateChanged("ROTATING KEY...")
                    } else {
                        listener.onError("Invalid API Key: $errMsg", isFatal = true, errorCode = "API_KEY_INVALID")
                        listener.onConnectionStateChanged("ERROR • INVALID KEY")
                    }
                } else if (isQuota) {
                    if (listener.onQuotaExceeded(apiKey, errMsg)) {
                        listener.onConnectionStateChanged("SWITCHING KEY...")
                    } else {
                        listener.onError("API Quota Exceeded: $errMsg", isFatal = true, errorCode = "QUOTA_EXCEEDED")
                        listener.onConnectionStateChanged("ERROR • QUOTA EXCEEDED")
                    }
                } else {
                    listener.onError("Gemini Error ($errCode): $errMsg", isFatal = false)
                }
                return
            }

            // 0. Server setupComplete handshake acknowledgment
            if (json.has("setupComplete")) {
                Log.i(TAG, "Server acknowledged setup: setupComplete received (thinkingMode=$thinkingMode). Session is now LIVE!")
                reconnectAttempts.set(0)
                if (!isSetupComplete.getAndSet(true)) {
                    listener.onSetupAccepted(activeModel, thinkingMode.name)
                    listener.onConnectionStateChanged("LIVE")
                    startSessionRenewal()
                }
                return
            }

            // Ensure session is marked ready if server sends content before explicit setupComplete
            if (!isSetupComplete.get() && (json.has("serverContent") || json.has("toolCall"))) {
                isSetupComplete.set(true)
                listener.onSetupAccepted(activeModel, thinkingMode.name)
                listener.onConnectionStateChanged("LIVE")
                startSessionRenewal()
            }

            // 1. Top-level toolCall
            val topToolCall = json.optJSONObject("toolCall")
            if (topToolCall != null) {
                val functionCalls = topToolCall.optJSONArray("functionCalls")
                if (functionCalls != null) {
                    for (i in 0 until functionCalls.length()) {
                        val call = functionCalls.getJSONObject(i)
                        val name = call.optString("name", "")
                        val id = call.optString("id", "")
                        val args = call.optJSONObject("args") ?: JSONObject()
                        if (name.isNotEmpty()) {
                            Log.i(TAG, "Gemini invoked toolCall: $name (id=$id)")
                            listener.onToolCall(id, name, args)
                        }
                    }
                }
                return
            }

            // 2. serverContent
            val serverContent = json.optJSONObject("serverContent")
            if (serverContent != null) {
                val scToolCall = serverContent.optJSONObject("toolCall")
                if (scToolCall != null) {
                    val functionCalls = scToolCall.optJSONArray("functionCalls")
                    if (functionCalls != null) {
                        for (i in 0 until functionCalls.length()) {
                            val call = functionCalls.getJSONObject(i)
                            val name = call.optString("name", "")
                            val id = call.optString("id", "")
                            val args = call.optJSONObject("args") ?: JSONObject()
                            if (name.isNotEmpty()) {
                                Log.i(TAG, "Gemini invoked toolCall (serverContent): $name (id=$id)")
                                listener.onToolCall(id, name, args)
                            }
                        }
                    }
                }

                val inputTrans = serverContent.optJSONObject("inputTranscription")
                if (inputTrans != null) {
                    var userText = inputTrans.optString("text", "").trim()
                    if (userText.isEmpty()) {
                        val parts = inputTrans.optJSONArray("parts")
                        if (parts != null) {
                            val sb = StringBuilder()
                            for (p in 0 until parts.length()) {
                                val pObj = parts.optJSONObject(p)
                                sb.append(pObj?.optString("text", "") ?: "")
                            }
                            userText = sb.toString().trim()
                        }
                    }
                    if (userText.isNotBlank()) {
                        listener.onUserTextReceived(userText)
                    }
                }

                var hasOutputTranscriptionText = false
                val outputTrans = serverContent.optJSONObject("outputTranscription")
                if (outputTrans != null) {
                    var outText = outputTrans.optString("text", "")
                    if (outText.isEmpty()) {
                        val parts = outputTrans.optJSONArray("parts")
                        if (parts != null) {
                            val sb = StringBuilder()
                            for (p in 0 until parts.length()) {
                                val pObj = parts.optJSONObject(p)
                                sb.append(pObj?.optString("text", "") ?: "")
                            }
                            outText = sb.toString()
                        }
                    }
                    if (outText.isNotEmpty()) {
                        hasOutputTranscriptionText = true
                        listener.onAssistantTextReceived(outText)
                    }
                }

                if (serverContent.optBoolean("interrupted", false)) {
                    Log.d(TAG, "Server signaled turn interrupted")
                    listener.onInterrupted()
                }

                val modelTurn = serverContent.optJSONObject("modelTurn")
                if (modelTurn != null) {
                    val parts = modelTurn.optJSONArray("parts")
                    if (parts != null) {
                        for (i in 0 until parts.length()) {
                            val part = parts.getJSONObject(i)
                            // Filter out internal thinking/reasoning parts and log them safely to Diagnostics
                            val isThought = part.optBoolean("thought", false)
                            if (isThought) {
                                val thoughtText = part.optString("text", "")
                                Log.d(TAG, "Suppressed model thought part: ${thoughtText.take(40)}")
                                if (thoughtText.isNotBlank()) {
                                    listener.onThinkingReceived(thoughtText, isLeak = false)
                                }
                                continue
                            }
                            val text = part.optString("text", "")
                            val isThinkingLeak = text.startsWith("**") && (
                                    text.contains("thinking", ignoreCase = true) ||
                                    text.contains("crafting", ignoreCase = true) ||
                                    text.contains("formulating", ignoreCase = true) ||
                                    text.contains("acknowledge", ignoreCase = true) ||
                                    text.contains("inquire", ignoreCase = true) ||
                                    text.contains("greeting", ignoreCase = true)
                            )
                            if (isThinkingLeak && text.isNotBlank()) {
                                listener.onThinkingReceived(text, isLeak = true)
                            }
                            if (text.isNotEmpty() && !isThinkingLeak && !hasOutputTranscriptionText) {
                                listener.onAssistantTextReceived(text)
                            }

                            val inlineData = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                            if (inlineData != null) {
                                val base64Data = inlineData.optString("data", "")
                                if (base64Data.isNotEmpty()) {
                                    val pcmBytes = Base64.decode(base64Data, Base64.DEFAULT)
                                    if (pcmBytes.size >= 2) {
                                        val validLen = pcmBytes.size and 1.inv()
                                        val aligned = if (validLen == pcmBytes.size) pcmBytes else pcmBytes.copyOf(validLen)
                                        if (aligned.isNotEmpty()) {
                                            listener.onAudioDataReceived(aligned)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                val isTurnDone = serverContent.optBoolean("turnComplete", false) ||
                                 serverContent.optBoolean("generationComplete", false) ||
                                 serverContent.optBoolean("endOfTurn", false)
                if (isTurnDone) {
                    Log.d(TAG, "Server signaled turnComplete/generationComplete")
                    listener.onTurnCompleted()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error parsing incoming server JSON: ${e.message}", e)
        }
    }

    fun sendToolResponse(callId: String, functionName: String, result: JSONObject) {
        try {
            val msg = JSONObject().apply {
                put("tool_response", JSONObject().apply {
                    put("function_responses", JSONArray().put(JSONObject().apply {
                        put("id", callId)
                        put("name", functionName)
                        put("response", result)
                    }))
                })
            }
            webSocket?.send(msg.toString())
            Log.d(TAG, "Sent tool_response for $functionName: $result")
        } catch (e: Exception) {
            Log.e(TAG, "sendToolResponse failed: ${e.message}", e)
        }
    }

    fun sendAudioChunk(pcm16k: ByteArray) {
        if (!isConnected.get() || !isSetupComplete.get() || pcm16k.isEmpty()) return

        try {
            val base64Audio = Base64.encodeToString(pcm16k, Base64.NO_WRAP)
            val json = "{\"realtimeInput\":{\"audio\":{\"mimeType\":\"audio/pcm;rate=16000\",\"data\":\"$base64Audio\"}}}"
            webSocket?.send(json)
        } catch (e: Exception) {
            Log.e(TAG, "Error sending audio chunk: ${e.message}")
        }
    }

    private var mediaChunksSent = 0
    private val lastVideoFrameSentAt = AtomicLong(0L)
    @Volatile
    private var useLegacyMediaChunksFormat = false

    /**
     * Streams real-time screen frames to Gemini Live (BidiGenerateContent).
     * When [forceImmediate] is true (explicit inspection/Q&A), bypasses the 1 FPS periodic throttle.
     */
    fun sendMediaChunk(jpegBytes: ByteArray, forceImmediate: Boolean = false) {
        if (!isConnected.get() || !isSetupComplete.get() || jpegBytes.isEmpty()) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (forceImmediate) {
            lastVideoFrameSentAt.set(now)
        } else {
            while (true) {
                val previous = lastVideoFrameSentAt.get()
                if (now - previous < 1000L) return
                if (lastVideoFrameSentAt.compareAndSet(previous, now)) break
            }
        }
        try {
            val base64Image = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
            val json = if (useLegacyMediaChunksFormat) {
                "{\"realtimeInput\":{\"mediaChunks\":[{\"mimeType\":\"image/jpeg\",\"data\":\"$base64Image\"}]}}"
            } else {
                "{\"realtimeInput\":{\"video\":{\"mimeType\":\"image/jpeg\",\"data\":\"$base64Image\"}}}"
            }
            val sent = webSocket?.send(json) ?: false
            mediaChunksSent++
            if (forceImmediate || mediaChunksSent % 10 == 1) {
                Log.i(TAG, "Sent video frame #$mediaChunksSent to Gemini Live (forced=$forceImmediate, legacy=$useLegacyMediaChunksFormat, sent=$sent, size=${jpegBytes.size / 1024} KB)")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error sending media chunk: ${e.message}")
        }
    }

    /**
     * Signals immediate end-of-speech audio flush on Gemini Live BidiGenerateContent
     * so response generation begins right away after client VAD detects silence.
     */
    fun sendAudioStreamEnd() {
        if (!isConnected.get() || !isSetupComplete.get()) return
        try {
            webSocket?.send("{\"realtimeInput\":{\"audioStreamEnd\":true}}")
        } catch (e: Exception) {
            Log.d(TAG, "sendAudioStreamEnd skipped: ${e.message}")
        }
    }

    /**
     * Immediately interrupts active Gemini Live generation upon client-side VAD barge-in
     * so queued server TTS chunks stop streaming right away.
     */
    fun sendClientInterrupt() {
        if (!isConnected.get() || !isSetupComplete.get()) return
        try {
            webSocket?.send("{\"client_content\":{\"turn_complete\":false}}")
            Log.i(TAG, "Sent immediate client_content barge-in interrupt")
        } catch (e: Exception) {
            Log.e(TAG, "sendClientInterrupt failed: ${e.message}")
        }
    }

    /**
     * Sends a text prompt to Gemini Live using the client_content turn protocol.
     */
    fun sendClientContent(text: String) {
        if (!isConnected.get() || !isSetupComplete.get() || text.isBlank()) return
        try {
            val msg = JSONObject().apply {
                put("client_content", JSONObject().apply {
                    put("turns", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().put(JSONObject().apply {
                            put("text", text)
                        }))
                    }))
                    put("turn_complete", true)
                })
            }
            webSocket?.send(msg.toString())
            Log.d(TAG, "Sent client_content: $text")
        } catch (e: Exception) {
            Log.e(TAG, "sendClientContent failed: ${e.message}", e)
        }
    }

    /**
     * Pushes live Vision Camera focus context (e.g. a user-drawn yellow circle region or
     * spoken target query) optionally paired with a fresh JPEG frame into the Live session.
     */
    fun sendVisionContext(
        contextPrompt: String,
        jpegBytes: ByteArray? = null,
        triggerTurn: Boolean = false
    ): Boolean {
        if (!isConnected.get() || !isSetupComplete.get() || contextPrompt.isBlank()) return false
        return try {
            if (jpegBytes != null && jpegBytes.isNotEmpty()) {
                sendMediaChunk(jpegBytes, forceImmediate = true)
            }
            val msg = JSONObject().apply {
                put("client_content", JSONObject().apply {
                    put("turns", JSONArray().put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().apply {
                            if (jpegBytes != null && jpegBytes.isNotEmpty()) {
                                put(JSONObject().apply {
                                    put("inlineData", JSONObject().apply {
                                        put("mimeType", "image/jpeg")
                                        put("data", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
                                    })
                                })
                            }
                            put(JSONObject().apply {
                                put("text", "[VISION FOCUS CONTEXT] $contextPrompt")
                            })
                        })
                    }))
                    put("turn_complete", triggerTurn)
                })
            }
            val sent = webSocket?.send(msg.toString()) ?: false
            Log.d(TAG, "Sent vision focus context (turnComplete=$triggerTurn, sent=$sent)")
            sent
        } catch (e: Exception) {
            Log.e(TAG, "sendVisionContext failed: ${e.message}", e)
            false
        }
    }

    private fun startSessionRenewal() {
        sessionRenewalJob?.cancel()
        sessionRenewalJob = coroutineScope?.launch(Dispatchers.IO) {
            delay(GeminiConstants.SESSION_RENEWAL_MS)
            if (isActive && !isManuallyStopped.get()) {
                Log.d(TAG, "9-minute session threshold reached. Seamlessly renewing session...")
                webSocket?.close(1000, "Session renewal")
            }
        }
    }

    fun pauseForNetworkOutage() {
        isPausedForOffline.set(true)
        isConnecting.set(false)
        stopTimers()
        reconnectJob?.cancel()
        reconnectJob = null
        isConnected.set(false)
        isSetupComplete.set(false)
        connectedNetworkGeneration.set(-1L)
        try {
            webSocket?.cancel()
        } catch (_: Exception) {}
        webSocket = null
        evictStaleConnections()
        listener.onConnectionStateChanged("OFFLINE")
    }

    fun resumeAfterNetworkRestored() {
        onNetworkConnectivityChanged(
            newGeneration = com.jarvis.assistant.automation.network.NetworkRecoveryManager.networkGeneration.value,
            cameFromOutage = true
        )
    }

    /**
     * Immediately resets stale/half-open sockets bound to a previous interface or pre-outage route
     * and initiates a fast reconnect on the active network.
     */
    fun onNetworkConnectivityChanged(newGeneration: Long, cameFromOutage: Boolean) {
        if (isManuallyStopped.get()) return
        if (!com.jarvis.assistant.automation.network.NetworkRecoveryManager.isNetworkCurrentlyPermitted()) {
            pauseForNetworkOutage()
            return
        }
        isPausedForOffline.set(false)
        reconnectAttempts.set(0)
        evictStaleConnections()

        val prevGen = connectedNetworkGeneration.get()
        val generationChanged = prevGen != -1L && prevGen != newGeneration
        val sessionReady = isConnected.get() && isSetupComplete.get()

        if (sessionReady && !cameFromOutage && !generationChanged) {
            listener.onConnectionStateChanged("LIVE")
            return
        }

        if (sessionReady && (cameFromOutage || generationChanged)) {
            reconnectNow("Network changed/restored (gen=$prevGen->$newGeneration); recycling live socket")
            return
        }

        // If connecting/reconnecting on an older network handle or stalled handshake, cancel & restart immediately
        if (isConnecting.get() || webSocket != null || reconnectJob?.isActive == true) {
            reconnectNow("Resetting stalled handshake after network restore (gen=$newGeneration)")
            return
        }

        reconnectJob?.cancel()
        reconnectJob = null
        initiateConnection()
    }

    fun reconnectNow(reason: String = "Stalled session recovery") {
        if (isManuallyStopped.get()) return
        if (!com.jarvis.assistant.automation.network.NetworkRecoveryManager.isNetworkCurrentlyPermitted()) {
            pauseForNetworkOutage()
            return
        }
        Log.w(TAG, "Forcing WebSocket reconnect: $reason")
        stopTimers()
        reconnectJob?.cancel()
        reconnectJob = null
        isPausedForOffline.set(false)
        isConnecting.set(false)
        isConnected.set(false)
        isSetupComplete.set(false)
        connectedNetworkGeneration.set(-1L)
        try {
            webSocket?.cancel()
        } catch (_: Exception) {}
        webSocket = null
        evictStaleConnections()
        listener.onConnectionStateChanged("RECONNECTING...")
        scheduleReconnect(delayMs = 40L)
    }

    private fun scheduleReconnect(delayMs: Long = 500L) {
        if (isManuallyStopped.get()) return
        if (!com.jarvis.assistant.automation.network.NetworkRecoveryManager.isNetworkCurrentlyPermitted()) {
            isPausedForOffline.set(true)
            listener.onConnectionStateChanged("OFFLINE")
            return
        }
        val attempt = reconnectAttempts.getAndIncrement()
        val effectiveDelayMs = computeReconnectBackoffMs(attempt, delayMs)
        reconnectJob?.cancel()
        reconnectJob = coroutineScope?.launch(Dispatchers.IO) {
            if (effectiveDelayMs > 0L) delay(effectiveDelayMs)
            if (!isManuallyStopped.get() && !isPausedForOffline.get()) {
                Log.d(TAG, "Attempting auto-reconnect (attempt=${attempt + 1}, delay=${effectiveDelayMs}ms)...")
                initiateConnection()
            }
        }
    }

    private fun stopTimers() {
        sessionRenewalJob?.cancel()
        sessionRenewalJob = null
    }

    fun disconnect() {
        isManuallyStopped.set(true)
        isPausedForOffline.set(false)
        isConnecting.set(false)
        stopTimers()
        reconnectJob?.cancel()
        reconnectJob = null
        isConnected.set(false)
        isSetupComplete.set(false)

        try {
            webSocket?.close(1000, "Client stopped session")
        } catch (e: Exception) {
            Log.e(TAG, "Error closing webSocket: ${e.message}")
        } finally {
            webSocket = null
        }
        listener.onConnectionStateChanged("OFFLINE")
    }

    /**
     * Tears down the current socket quietly during API key rotation or seamless reconnects
     * without broadcasting OFFLINE or letting stale retry timers fire.
     */
    fun disconnectQuietly(reason: String = "Switching API key") {
        isManuallyStopped.set(true)
        isPausedForOffline.set(false)
        isConnecting.set(false)
        stopTimers()
        reconnectJob?.cancel()
        reconnectJob = null
        isConnected.set(false)
        isSetupComplete.set(false)
        try {
            webSocket?.close(1000, reason)
        } catch (e: Exception) {
            Log.e(TAG, "Error quietly closing webSocket: ${e.message}")
        } finally {
            webSocket = null
        }
    }
}
