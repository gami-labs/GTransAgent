package net.gtransagent.translator

import com.google.gson.Gson
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.grpc.Status
import io.grpc.StatusRuntimeException
import net.gtransagent.AgentFactory
import net.gtransagent.translator.support.LlmTranslationSupport
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.net.InetSocketAddress
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic offline unit and mock-HTTP contract tests for all upgraded LLM translators and YAML templates.
 */
class LlmTranslatorsUnitTest {

    private val gson = Gson()
    private lateinit var server: HttpServer
    private var baseUrl: String = ""

    data class CapturedRequest(
        val method: String,
        val path: String,
        val query: String?,
        val headers: Map<String, List<String>>,
        val body: String
    )

    private val capturedRequests = CopyOnWriteArrayList<CapturedRequest>()

    @BeforeEach
    fun setUp() {
        LlmTranslationSupport.resetCapabilityCacheForTest()
        capturedRequests.clear()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @AfterEach
    fun tearDown() {
        server.stop(0)
        LlmTranslationSupport.resetCapabilityCacheForTest()
    }

    private fun registerHandler(path: String, responder: (HttpExchange, String) -> Pair<Int, String>) {
        server.createContext(path) { exchange ->
            val bodyBytes = exchange.requestBody.readBytes()
            val bodyStr = String(bodyBytes, StandardCharsets.UTF_8)
            capturedRequests.add(
                CapturedRequest(
                    method = exchange.requestMethod,
                    path = exchange.requestURI.path,
                    query = exchange.requestURI.rawQuery,
                    headers = exchange.requestHeaders.toMap(),
                    body = bodyStr
                )
            )
            val (status, respBody) = responder(exchange, bodyStr)
            val outBytes = respBody.toByteArray(StandardCharsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
            exchange.sendResponseHeaders(status, outBytes.size.toLong())
            exchange.responseBody.use { it.write(outBytes) }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun loadConfigWithDummyKey(translatorCode: String, dummyKey: String = "test-secret-api-key-12345"): MutableMap<String, Any?> {
        val raw = AgentFactory.loadTranslatorConfigMap(translatorCode) as Map<String, Any?>
        val copy = LinkedHashMap<String, Any?>(raw)
        copy["apiKey"] = dummyKey
        return copy
    }

    @Test
    fun `all editable YAML templates initialize cleanly and map to upgraded gaminik-server models`() {
        val expectations = listOf(
            Triple(GeminiTranslator.NAME, GeminiTranslator(), listOf("gemini-3.1-flash-lite", "gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-helium")),
            Triple(OpenAITranslator.NAME, OpenAITranslator(), listOf("gpt-6-luna", "gpt-5.4-nano", "gpt-5.4-mini", "gpt-4o-mini")),
            Triple(AnthropicTranslator.NAME, AnthropicTranslator(), listOf("claude-haiku-5-5", "claude-haiku-4-5")),
            Triple(DeepSeekTranslator.NAME, DeepSeekTranslator(), listOf("deepseek-flash", "deepseek-chat")),
            Triple(AliyunBailianTranslator.NAME, AliyunBailianTranslator(), listOf("qwen3.8-flash", "qwen-plus", "deepseek-v4.1-flash-aliyun")),
            Triple(BigModelTranslator.NAME, BigModelTranslator(), listOf("glm-5.3-flashx", "glm-5.3-flash")),
            Triple(VolcengineArkTranslator.NAME, VolcengineArkTranslator(), listOf("doubao-seed-2.1-lite", "deepseek-v4.1-flash-volcengine")),
            Triple(MistralTranslator.NAME, MistralTranslator(), listOf("mistral-small-2603", "mistral-small")),
            Triple(XAITranslator.NAME, XAITranslator(), listOf("grok-4-1-fast", "grok-3-mini")),
            Triple(MiMoTranslator.NAME, MiMoTranslator(), listOf("mimo-v2.6-flash", "mimo-v2.6-pro"))
        )

        for ((code, translator, expectedEngineCodes) in expectations) {
            try {
                val cfg = loadConfigWithDummyKey(code)
                assertTrue(translator.init(cfg), "Expected $code translator to initialize from $code.yaml")
                val actualCodes = translator.getSupportedEngines().map { it.code }
                assertEquals(expectedEngineCodes, actualCodes, "Engine codes mismatch in $code.yaml")
            } finally {
                translator.destroy()
            }
        }
    }

    @Test
    fun `Gemini URL normalization and model-aware thinkingConfig rules`() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent",
            GeminiTranslator.buildRequestUrl("https://generativelanguage.googleapis.com/v1beta/models/", "gemini-3.5-flash-lite")
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.5-flash-lite:generateContent",
            GeminiTranslator.buildRequestUrl("https://generativelanguage.googleapis.com/v1beta/models", "models/gemini-3.5-flash-lite")
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-helium:generateContent",
            GeminiTranslator.buildRequestUrl("https://generativelanguage.googleapis.com/v1beta", "gemini-helium")
        )
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/tunedModels/custom-123:generateContent",
            GeminiTranslator.buildRequestUrl("https://generativelanguage.googleapis.com/v1beta/models/", "tunedModels/custom-123")
        )

        // Gemini 3 / Helium / Gemini 4 thinkingLevel mapping
        assertEquals(mapOf("thinkingLevel" to "minimal"), GeminiTranslator.resolveThinkingConfig("gemini-3.1-flash-lite", false, null))
        assertEquals(mapOf("thinkingLevel" to "minimal"), GeminiTranslator.resolveThinkingConfig("gemini-3.5-flash-lite", false, null))
        assertEquals(mapOf("thinkingLevel" to "minimal"), GeminiTranslator.resolveThinkingConfig("gemini-helium", false, null))
        assertEquals(mapOf("thinkingLevel" to "low"), GeminiTranslator.resolveThinkingConfig("gemini-3.8-flash", false, null))
        assertEquals(mapOf("thinkingLevel" to "low"), GeminiTranslator.resolveThinkingConfig("gemini-3.8-flash", false, "minimal"))
        assertEquals(mapOf("thinkingLevel" to "low"), GeminiTranslator.resolveThinkingConfig("gemini-4-carbon", false, null))
        assertEquals(mapOf("thinkingLevel" to "high"), GeminiTranslator.resolveThinkingConfig("gemini-helium", true, null))

        // Gemini 2.5 thinkingBudget backward compatibility & non-thinking omission
        assertEquals(mapOf("thinkingBudget" to 0), GeminiTranslator.resolveThinkingConfig("gemini-2.5-flash-lite", false, null))
        assertNull(GeminiTranslator.resolveThinkingConfig("gemini-2.5-pro", false, null))
        assertNull(GeminiTranslator.resolveThinkingConfig("gemini-2.0-flash", false, null))
        assertNull(GeminiTranslator.resolveThinkingConfig("gemma-3-27b-it", false, null))
    }

    @Test
    fun `GeminiTranslator sends header auth, responseSchema, 4 safety categories, skips thought parts, and bounds 404 error`() {
        registerHandler("/v1beta/models/gemini-3.1-flash-lite:generateContent") { _, _ ->
            200 to """
                {
                  "candidates": [
                    {
                      "content": {
                        "role": "model",
                        "parts": [
                          {"thought": true, "text": "Internal reasoning that must be ignored"},
                          {"text": "{\"translations\":[{\"id\":1,\"text\":\"你好世界\"}]}"}
                        ]
                      },
                      "finishReason": "STOP"
                    }
                  ]
                }
            """.trimIndent()
        }
        registerHandler("/v1beta/models/retired-model:generateContent") { _, _ ->
            val longTail = "X".repeat(600)
            404 to """
                {
                  "error": {
                    "code": 404,
                    "message": "This model models/retired-model is no longer available with key test-secret-api-key-12345. $longTail",
                    "status": "NOT_FOUND"
                  }
                }
            """.trimIndent()
        }

        val translator = GeminiTranslator()
        try {
            val cfg = loadConfigWithDummyKey(GeminiTranslator.NAME)
            cfg["url"] = "$baseUrl/v1beta"
            cfg["engineMapping"] = linkedMapOf(
                "gemini-3.1-flash-lite" to mapOf("name" to "Gemini 3.1 Flash-Lite", "model" to "models/gemini-3.1-flash-lite"),
                "retired" to mapOf("name" to "Retired", "model" to "retired-model")
            )
            assertTrue(translator.init(cfg))

            val output = translator.sendRequest(
                requestId = "req-1",
                sourceLang = "en",
                targetLang = "zh_Hans",
                inputs = listOf("Hello world"),
                engineCode = "gemini-3.1-flash-lite",
                glossaryWords = null,
                glossaryIgnoreCase = true,
                previousTranslationInputs = emptyList(),
                customPrompt = ""
            )
            assertEquals(listOf("你好世界"), output)

            val captured = capturedRequests.single()
            assertNull(captured.query, "API key must not be leaked in URL query string")
            assertEquals("test-secret-api-key-12345", captured.headers["X-goog-api-key"]?.firstOrNull())

            @Suppress("UNCHECKED_CAST")
            val reqJson = gson.fromJson(captured.body, Map::class.java) as Map<String, Any?>
            val genCfg = reqJson["generationConfig"] as Map<*, *>
            assertEquals("application/json", genCfg["responseMimeType"])
            assertNotNull(genCfg["responseSchema"], "Expected Gemini responseSchema to be sent")
            assertEquals(mapOf("thinkingLevel" to "minimal"), genCfg["thinkingConfig"])

            val safetyList = reqJson["safetySettings"] as List<Map<*, *>>
            assertEquals(4, safetyList.size)
            assertFalse(safetyList.any { it["category"] == "HARM_CATEGORY_CIVIC_INTEGRITY" })

            // Verify 404 error redacts secret key and stays within HTTP/2 wire-size budget
            val ex = assertThrows(StatusRuntimeException::class.java) {
                translator.sendRequest(
                    requestId = "req-2",
                    sourceLang = "en",
                    targetLang = "zh_Hans",
                    inputs = listOf("Hello"),
                    engineCode = "retired",
                    glossaryWords = null,
                    glossaryIgnoreCase = true,
                    previousTranslationInputs = emptyList(),
                    customPrompt = ""
                )
            }
            assertEquals(Status.Code.UNAVAILABLE, ex.status.code)
            val desc = ex.status.description.orEmpty()
            assertTrue(desc.contains("model:retired-model"))
            assertTrue(desc.contains("code:404"))
            assertFalse(desc.contains("test-secret-api-key-12345"), "Secret API key must be redacted from gRPC status")
            assertTrue(desc.length <= 320, "gRPC status description must stay bounded for HTTP/2 headers, got ${desc.length}")
        } finally {
            translator.destroy()
        }
    }

    @Test
    fun `OpenAITranslator supports Responses API for gpt-6-luna and omits reasoning for gpt-4o-mini`() {
        registerHandler("/v1/responses") { _, _ ->
            200 to """
                {
                  "id": "resp_1",
                  "status": "completed",
                  "output": [
                    {"type": "reasoning", "summary": []},
                    {
                      "type": "message",
                      "content": [
                        {"type": "output_text", "text": "{\"translations\":[{\"id\":1,\"text\":\"Hola\"}]}"}
                      ]
                    }
                  ],
                  "usage": {"input_tokens": 20, "output_tokens": 10, "total_tokens": 30}
                }
            """.trimIndent()
        }

        val translator = OpenAITranslator()
        try {
            val cfg = loadConfigWithDummyKey(OpenAITranslator.NAME)
            cfg["url"] = "$baseUrl/v1/responses"
            assertTrue(translator.init(cfg))

            val lunaRes = translator.sendRequest("r1", "en", "es", listOf("Hi"), "gpt-6-luna", null, true, emptyList(), "")
            assertEquals(listOf("Hola"), lunaRes)

            val miniRes = translator.sendRequest("r2", "en", "es", listOf("Hi"), "gpt-4o-mini", null, true, emptyList(), "")
            assertEquals(listOf("Hola"), miniRes)

            val lunaBody = gson.fromJson(capturedRequests[0].body, Map::class.java)
            assertEquals("gpt-6-luna", lunaBody["model"])
            assertNotNull(lunaBody["input"], "Responses API must use 'input' field")
            assertNull(lunaBody["messages"])
            assertEquals(mapOf("effort" to "none"), lunaBody["reasoning"])
            assertNotNull(lunaBody["text"])

            val miniBody = gson.fromJson(capturedRequests[1].body, Map::class.java)
            assertEquals("gpt-4o-mini", miniBody["model"])
            assertNull(miniBody["reasoning"], "Non-reasoning gpt-4o-mini must omit reasoning field")
        } finally {
            translator.destroy()
        }
    }

    @Test
    fun `AnthropicTranslator uses top-level system, max_tokens 8192, output_config schema, and downgrades on 400`() {
        val callCount = AtomicInteger(0)
        registerHandler("/v1/messages") { _, body ->
            val attempt = callCount.incrementAndGet()
            if (attempt == 1 && body.contains("output_config")) {
                400 to """{"error":{"type":"invalid_request_error","message":"output_config: Extra inputs are not permitted"}}"""
            } else {
                200 to """
                    {
                      "content": [
                        {"type": "thinking", "thinking": "hidden thought"},
                        {"type": "text", "text": "```json\n{\"translations\":[{\"id\":1,\"text\":\"Bonjour\"}]}\n```"}
                      ],
                      "stop_reason": "end_turn",
                      "usage": {"input_tokens": 15, "output_tokens": 8}
                    }
                """.trimIndent()
            }
        }

        val translator = AnthropicTranslator()
        try {
            val cfg = loadConfigWithDummyKey(AnthropicTranslator.NAME)
            cfg["url"] = "$baseUrl/v1/messages"
            assertTrue(translator.init(cfg))

            val res = translator.sendRequest("r1", "en", "fr", listOf("Hello"), "claude-haiku-5-5", null, true, emptyList(), "")
            assertEquals(listOf("Bonjour"), res)
            assertEquals(2, capturedRequests.size, "Expected automatic downgrade retry when output_config is rejected")

            val firstReq = gson.fromJson(capturedRequests[0].body, Map::class.java)
            assertEquals("claude-haiku-5-5", firstReq["model"])
            assertEquals(8192.0, firstReq["max_tokens"])
            assertTrue(firstReq["system"].toString().isNotBlank(), "Anthropic must send top-level system prompt")
            val messages = firstReq["messages"] as List<Map<*, *>>
            assertEquals(1, messages.size, "Anthropic messages must not contain role='system'")
            assertEquals("user", messages[0]["role"])
            assertEquals(mapOf("type" to "disabled"), firstReq["thinking"])
            assertNotNull(firstReq["output_config"])

            val secondReq = gson.fromJson(capturedRequests[1].body, Map::class.java)
            assertNull(secondReq["output_config"], "Second attempt must omit output_config after downgrade")
        } finally {
            translator.destroy()
        }
    }

    @Test
    fun `BigModel GLM-5_3, VolcengineArk Doubao-Seed, Aliyun Qwen 3_8, DeepSeek, Mistral, and xAI send expected payloads`() {
        registerHandler("/chat/completions") { _, _ ->
            200 to """{"choices":[{"finish_reason":"stop","message":{"role":"assistant","content":"{\"translations\":[{\"id\":1,\"text\":\"OK\"}]}"}}]}"""
        }

        // 1. BigModel GLM-5.3-FlashX: always-on thinking with reasoning_effort = "low" and max_tokens = 8192
        BigModelTranslator().let { t ->
            try {
                val cfg = loadConfigWithDummyKey(BigModelTranslator.NAME)
                cfg["url"] = "$baseUrl/chat/completions"
                assertTrue(t.init(cfg))
                assertEquals(listOf("OK"), t.sendRequest("1", "en", "zh_Hans", listOf("Hi"), "glm-5.3-flashx", null, true, emptyList(), ""))
                val body = gson.fromJson(capturedRequests.last().body, Map::class.java)
                assertEquals("glm-5.3-flashx", body["model"])
                assertEquals(8192.0, body["max_tokens"])
                assertEquals(mapOf("type" to "enabled"), body["thinking"])
                assertEquals("low", body["reasoning_effort"])
            } finally {
                t.destroy()
            }
        }

        // 2. VolcengineArk Doubao-Seed-2.1-Lite: thinking disabled + strict json_schema
        VolcengineArkTranslator().let { t ->
            try {
                val cfg = loadConfigWithDummyKey(VolcengineArkTranslator.NAME)
                cfg["url"] = "$baseUrl/chat/completions"
                assertTrue(t.init(cfg))
                assertEquals(listOf("OK"), t.sendRequest("2", "en", "zh_Hans", listOf("Hi"), "doubao-seed-2.1-lite", null, true, emptyList(), ""))
                val body = gson.fromJson(capturedRequests.last().body, Map::class.java)
                assertEquals("doubao-seed-2-1-lite-260915", body["model"])
                assertEquals(mapOf("type" to "disabled"), body["thinking"])
                assertEquals("json_schema", (body["response_format"] as Map<*, *>)["type"])
            } finally {
                t.destroy()
            }
        }

        // 3. AliyunBailian Qwen 3.8 Flash: enable_thinking = false + strict json_schema
        AliyunBailianTranslator().let { t ->
            try {
                val cfg = loadConfigWithDummyKey(AliyunBailianTranslator.NAME)
                cfg["url"] = "$baseUrl/chat/completions"
                assertTrue(t.init(cfg))
                assertEquals(listOf("OK"), t.sendRequest("3", "en", "zh_Hans", listOf("Hi"), "qwen3.8-flash", null, true, emptyList(), ""))
                val body = gson.fromJson(capturedRequests.last().body, Map::class.java)
                assertEquals("qwen3.8-flash", body["model"])
                assertEquals(false, body["enable_thinking"])
                assertEquals("json_schema", (body["response_format"] as Map<*, *>)["type"])
            } finally {
                t.destroy()
            }
        }

        // 4. DeepSeek Flash: thinking disabled + max_tokens = 8192 + json_object
        DeepSeekTranslator().let { t ->
            try {
                val cfg = loadConfigWithDummyKey(DeepSeekTranslator.NAME)
                cfg["url"] = "$baseUrl/chat/completions"
                assertTrue(t.init(cfg))
                assertEquals(listOf("OK"), t.sendRequest("4", "en", "zh_Hans", listOf("Hi"), "deepseek-flash", null, true, emptyList(), ""))
                val body = gson.fromJson(capturedRequests.last().body, Map::class.java)
                assertEquals("deepseek-flash", body["model"])
                assertEquals(8192.0, body["max_tokens"])
                assertEquals(mapOf("type" to "disabled"), body["thinking"])
                assertEquals("json_object", (body["response_format"] as Map<*, *>)["type"])
            } finally {
                t.destroy()
            }
        }

        // 5. Mistral Small 2603 & xAI Grok 4.1 Fast: strict json_schema
        MistralTranslator().let { t ->
            try {
                val cfg = loadConfigWithDummyKey(MistralTranslator.NAME)
                cfg["url"] = "$baseUrl/chat/completions"
                assertTrue(t.init(cfg))
                assertEquals(listOf("OK"), t.sendRequest("5", "en", "zh_Hans", listOf("Hi"), "mistral-small-2603", null, true, emptyList(), ""))
                val body = gson.fromJson(capturedRequests.last().body, Map::class.java)
                assertEquals("mistral-small-2603", body["model"])
                assertEquals("json_schema", (body["response_format"] as Map<*, *>)["type"])
            } finally {
                t.destroy()
            }
        }

        XAITranslator().let { t ->
            try {
                val cfg = loadConfigWithDummyKey(XAITranslator.NAME)
                cfg["url"] = "$baseUrl/chat/completions"
                cfg["enableThinking"] = false
                assertTrue(t.init(cfg))
                assertEquals(listOf("OK"), t.sendRequest("6", "en", "zh_Hans", listOf("Hi"), "grok-4-1-fast", null, true, emptyList(), ""))
                val body = gson.fromJson(capturedRequests.last().body, Map::class.java)
                assertEquals("grok-4-1-fast-non-reasoning", body["model"])
                assertEquals("json_schema", (body["response_format"] as Map<*, *>)["type"])
                assertNull(body["reasoning_effort"], "Non-reasoning Grok model must omit reasoning_effort")
            } finally {
                t.destroy()
            }
        }
    }
}
