package com.antigravity.remoteapp

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** One function call requested by the model. */
data class PhoneAgentToolCall(val id: String, val name: String, val args: JSONObject)

/** Parsed model reply: plain text and/or tool calls. */
data class PhoneAgentLlmReply(val text: String, val toolCalls: List<PhoneAgentToolCall>)

/** Provider-neutral transcript row. Roles: "user", "assistant", "tool". */
data class PhoneAgentChatMessage(
    val role: String,
    val text: String,
    val toolCalls: List<PhoneAgentToolCall> = emptyList(),
    val toolCallId: String = "",
    val toolName: String = ""
)

/** Callbacks into the UI layer while one agent turn runs. */
interface PhoneAgentRunCallbacks {
    fun onStatus(text: String)
    fun onToolCallStart(name: String, argsSummary: String)
    fun onToolCallResult(name: String, result: PhoneToolResult)
    fun onConfirmAction(title: String, message: String): Boolean
    fun onAssistantMessage(text: String)
    fun onError(message: String)
    fun onFinished()
}

/** Pure Kotlin/org.json wire-format helpers for Gemini and OpenAI-compatible APIs. */
object PhoneAgentLlmProtocol {
    const val SYSTEM_PROMPT = "You are Antigravity Phone Agent running locally on the user's Android phone. Use tools to check device status, set alarms/timers, manage clipboard/notifications, launch whitelisted apps, read/write authorized folders, and navigate Antigravity tabs. NEVER attempt to change permissions, whitelists, API keys, or security settings. Reply concisely in the user's language."

    fun buildGeminiEndpoint(baseUrl: String, model: String, apiKey: String): String {
        val m = model.trim().ifEmpty { PhoneAgentProvider.GEMINI.defaultModel }
        return "${baseUrl.trim().trimEnd('/')}/models/$m:generateContent?key=${apiKey.trim()}"
    }

    fun buildOpenAiEndpoint(baseUrl: String): String = "${baseUrl.trim().trimEnd('/')}/chat/completions"

    fun buildGeminiRequest(history: List<PhoneAgentChatMessage>, tools: List<PhoneToolSpec>): JSONObject {
        val contents = JSONArray()
        for (msg in history) {
            val parts = JSONArray()
            if (msg.role == "tool") {
                parts.put(
                    JSONObject().put(
                        "functionResponse",
                        JSONObject().put("name", msg.toolName).put("response", JSONObject().put("output", msg.text))
                    )
                )
            } else {
                if (msg.text.isNotBlank()) parts.put(JSONObject().put("text", msg.text))
                for (tc in msg.toolCalls) {
                    parts.put(JSONObject().put("functionCall", JSONObject().put("name", tc.name).put("args", tc.args)))
                }
            }
            if (parts.length() > 0) {
                val role = if (msg.role == "assistant") "model" else "user"
                contents.put(JSONObject().put("role", role).put("parts", parts))
            }
        }
        val declarations = JSONArray()
        for (t in tools) {
            declarations.put(
                JSONObject().put("name", t.name).put("description", t.description).put("parameters", t.parametersJson)
            )
        }
        val request = JSONObject()
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", SYSTEM_PROMPT))))
            .put("contents", contents)
            .put("generationConfig", JSONObject().put("temperature", 0.2))
        if (declarations.length() > 0) request.put("tools", JSONArray().put(JSONObject().put("functionDeclarations", declarations)))
        return request
    }

    fun buildOpenAiRequest(model: String, history: List<PhoneAgentChatMessage>, tools: List<PhoneToolSpec>): JSONObject {
        val messages = JSONArray().put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
        for (msg in history) {
            when (msg.role) {
                "tool" -> messages.put(
                    JSONObject().put("role", "tool").put("tool_call_id", msg.toolCallId).put("content", msg.text)
                )
                "assistant" -> {
                    val row = JSONObject().put("role", "assistant").put("content", msg.text)
                    if (msg.toolCalls.isNotEmpty()) {
                        val calls = JSONArray()
                        for (tc in msg.toolCalls) {
                            calls.put(
                                JSONObject().put("id", tc.id).put("type", "function")
                                    .put("function", JSONObject().put("name", tc.name).put("arguments", tc.args.toString()))
                            )
                        }
                        row.put("tool_calls", calls)
                    }
                    messages.put(row)
                }
                else -> messages.put(JSONObject().put("role", "user").put("content", msg.text))
            }
        }
        val request = JSONObject()
            .put("model", model.trim().ifEmpty { PhoneAgentProvider.OPENAI.defaultModel })
            .put("messages", messages)
            .put("temperature", 0.2)
        if (tools.isNotEmpty()) {
            val arr = JSONArray()
            for (t in tools) {
                arr.put(
                    JSONObject().put("type", "function").put(
                        "function",
                        JSONObject().put("name", t.name).put("description", t.description).put("parameters", t.parametersJson)
                    )
                )
            }
            request.put("tools", arr).put("tool_choice", "auto")
        }
        return request
    }

    fun parseGeminiResponse(body: String): PhoneAgentLlmReply {
        val parts = try {
            JSONObject(body).optJSONArray("candidates")?.optJSONObject(0)?.optJSONObject("content")?.optJSONArray("parts")
        } catch (e: Exception) {
            null
        } ?: return PhoneAgentLlmReply("", emptyList())
        val texts = ArrayList<String>()
        val calls = ArrayList<PhoneAgentToolCall>()
        for (i in 0 until parts.length()) {
            val part = parts.optJSONObject(i) ?: continue
            val chunk = part.optString("text", "")
            if (chunk.isNotBlank()) texts.add(chunk)
            val fc = part.optJSONObject("functionCall") ?: continue
            val name = fc.optString("name", "").trim()
            if (name.isEmpty()) continue
            calls.add(PhoneAgentToolCall("gemini_${i}_$name", name, fc.optJSONObject("args") ?: JSONObject()))
        }
        return PhoneAgentLlmReply(texts.joinToString("\n").trim(), calls)
    }

    fun parseOpenAiResponse(body: String): PhoneAgentLlmReply {
        val message = try {
            JSONObject(body).optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
        } catch (e: Exception) {
            null
        } ?: return PhoneAgentLlmReply("", emptyList())
        val calls = ArrayList<PhoneAgentToolCall>()
        val arr = message.optJSONArray("tool_calls")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val fn = arr.optJSONObject(i)?.optJSONObject("function") ?: continue
                val name = fn.optString("name", "").trim()
                if (name.isEmpty()) continue
                val rawArgs = fn.optString("arguments", "").trim()
                val args = try {
                    if (rawArgs.isEmpty()) JSONObject() else JSONObject(rawArgs)
                } catch (e: Exception) {
                    JSONObject()
                }
                val id = arr.optJSONObject(i).optString("id", "").trim().ifEmpty { "call_$i" }
                calls.add(PhoneAgentToolCall(id, name, args))
            }
        }
        return PhoneAgentLlmReply(message.optString("content", "").trim(), calls)
    }
}

/** Drives tool-calling rounds against the configured LLM and executes tools locally. */
class PhoneAgentLlmClient(private val context: Context, private val engine: PhoneAgentEngine) {
    private companion object {
        const val MAX_TOOL_ROUNDS = 6
        const val CONNECT_TIMEOUT_MS = 20_000
        const val READ_TIMEOUT_MS = 60_000
        const val MAX_HISTORY = 40
        const val MAX_RESULT_CHARS = 4_000
        const val MAX_ARGS_SUMMARY = 160
    }

    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "phone-agent-llm").apply { isDaemon = true } }
    private val cancelFlag = AtomicBoolean(false)

    fun cancelCurrentRun() {
        cancelFlag.set(true)
    }

    fun runTurn(history: List<PhoneAgentChatMessage>, userMessage: String, callbacks: PhoneAgentRunCallbacks) {
        cancelFlag.set(false)
        executor.execute {
            try {
                executeTurn(history, userMessage, callbacks)
            } catch (e: Exception) {
                callbacks.onError(e.message ?: "Phone agent request failed")
            } finally {
                callbacks.onFinished()
            }
        }
    }

    private fun executeTurn(history: List<PhoneAgentChatMessage>, userMessage: String, callbacks: PhoneAgentRunCallbacks) {
        if (!PhoneAgentConfig.isEnabled(context)) {
            callbacks.onError("Phone Agent is disabled in settings.")
            return
        }
        if (!PhoneAgentConfig.hasApiKey(context)) {
            callbacks.onError("Add an API key in Phone Agent settings first.")
            return
        }
        val apiKey = PhoneAgentConfig.getApiKey(context).trim()
        val gemini = PhoneAgentConfig.getProvider(context) == PhoneAgentProvider.GEMINI
        val baseUrl = PhoneAgentConfig.getBaseUrl(context)
        val model = PhoneAgentConfig.getModel(context)
        val tools = engine.toolSpecs()
        val convo = ArrayList<PhoneAgentChatMessage>()
        convo.addAll(history.takeLast(MAX_HISTORY))
        convo.add(PhoneAgentChatMessage("user", userMessage.trim()))

        for (round in 0 until MAX_TOOL_ROUNDS) {
            if (cancelFlag.get()) return callbacks.onError("Cancelled")
            val endpoint = if (gemini) PhoneAgentLlmProtocol.buildGeminiEndpoint(baseUrl, model, apiKey)
            else PhoneAgentLlmProtocol.buildOpenAiEndpoint(baseUrl)
            val payload = if (gemini) PhoneAgentLlmProtocol.buildGeminiRequest(convo, tools)
            else PhoneAgentLlmProtocol.buildOpenAiRequest(model, convo, tools)
            callbacks.onStatus(if (round == 0) "Thinking\u2026" else "Thinking (step ${round + 1})\u2026")
            val body = postJson(endpoint, payload.toString(), apiKey, gemini)
            if (cancelFlag.get()) return callbacks.onError("Cancelled")
            val reply = if (gemini) PhoneAgentLlmProtocol.parseGeminiResponse(body)
            else PhoneAgentLlmProtocol.parseOpenAiResponse(body)
            if (reply.toolCalls.isEmpty()) {
                callbacks.onAssistantMessage(reply.text.ifBlank { "Done." })
                return
            }
            convo.add(PhoneAgentChatMessage("assistant", reply.text, toolCalls = reply.toolCalls))
            if (reply.text.isNotBlank()) callbacks.onAssistantMessage(reply.text)
            for (tc in reply.toolCalls) {
                if (cancelFlag.get()) return callbacks.onError("Cancelled")
                callbacks.onToolCallStart(tc.name, clip(tc.args.toString(), MAX_ARGS_SUMMARY))
                val result = engine.executeTool(tc.name, tc.args) { title, message -> callbacks.onConfirmAction(title, message) }
                if (cancelFlag.get()) return callbacks.onError("Cancelled")
                callbacks.onToolCallResult(tc.name, result)
                convo.add(
                    PhoneAgentChatMessage("tool", clip(result.output, MAX_RESULT_CHARS), toolCallId = tc.id, toolName = tc.name)
                )
            }
        }
        callbacks.onError("Stopped after $MAX_TOOL_ROUNDS tool rounds.")
    }

    private fun postJson(url: String, payload: String, apiKey: String, gemini: Boolean): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            conn.doOutput = true
            conn.useCaches = false
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.setRequestProperty("Accept", "application/json")
            if (!gemini) conn.setRequestProperty("Authorization", "Bearer $apiKey")
            conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) throw IllegalStateException("HTTP $code: ${extractError(body)}")
            return body
        } finally {
            conn.disconnect()
        }
    }

    private fun extractError(body: String): String {
        if (body.isBlank()) return "empty response"
        return try {
            JSONObject(body).optJSONObject("error")?.optString("message", "").orEmpty().ifBlank { body.take(220) }
        } catch (e: Exception) {
            body.take(220)
        }
    }

    private fun clip(text: String, max: Int): String = if (text.length <= max) text else text.take(max) + "\u2026"
}
