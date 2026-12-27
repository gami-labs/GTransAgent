package net.gtransagent.internal

import io.github.haibiiin.json.repair.JSONRepair
import net.gtransagent.translator.support.LlmTranslationSupport
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.net.InetAddress
import java.net.NetworkInterface


object CommonUtils {
    private val logger: Logger = LoggerFactory.getLogger(this::class.java)

    private val jsonRepair = JSONRepair()

    fun getLang(language: String): String {
        return language.split(Regex("[_\\-]"))[0]
    }

    fun textsToJson(texts: List<String>): String {
        val list = mutableListOf<Map<String, Any>>()
        texts.forEachIndexed { index, s ->
            list.add(mutableMapOf(Pair("id", index + 1), Pair("text", s)))
        }
        return LlmTranslationSupport.strictMapper.writeValueAsString(list)
    }


    fun jsonToTextsWithIndex(jsonStr: String, inputs: List<String>): List<String> {
        try {
            val normalizedJson = LlmTranslationSupport.normalizeLlmJsonText(jsonStr)
            val rootMap: Map<*, *> = try {
                LlmTranslationSupport.strictMapper.readValue(normalizedJson, Map::class.java)
            } catch (e: Exception) {
                logger.warn("jsonToTextsWithIndex error:$e, jsonStr:$normalizedJson, try lenient JSON parser")
                LlmTranslationSupport.lenientMapper.readValue(normalizedJson, Map::class.java)
            }

            if (rootMap.isEmpty()) {
                logger.warn("jsonToTextsWithIndex jsonStr is empty:$jsonStr")
                return emptyList()
            }

            val dataList = LlmTranslationSupport.extractTranslationsList(rootMap)
                ?: throw IllegalArgumentException("No translation list found in JSON keys: ${rootMap.keys}")

            val map = mutableMapOf<Int, String>()
            dataList.forEach { any ->
                val itemMap = any as? Map<*, *> ?: return@forEach
                val rawId = itemMap["id"] ?: return@forEach
                val index = if (rawId is Number) {
                    rawId.toInt()
                } else {
                    rawId.toString().trim().toInt()
                }
                val textVal = itemMap["text"]?.toString()
                if (textVal != null) {
                    map[index] = textVal
                }
            }

            val texts = mutableListOf<String>()
            inputs.forEachIndexed { index, text ->
                val key = index + 1
                if (map.contains(key)) {
                    texts.add(map[key]!!)
                } else {
                    logger.warn("jsonToTextsWithIndex miss key:$key, item:$text, jsonStr:$jsonStr, input:$inputs")
                    texts.add(text)
                }
            }

            return texts
        } catch (e: Exception) {
            logger.warn("jsonToTextsWithIndex error:$e, jsonStr:$jsonStr, inputs:$inputs")
            throw e
        }
    }

    /**
     * Repair malformed JSON text produced by LLMs.
     */
    fun jsonRepair(input: String): String {
        return jsonRepair.handle(input)
    }


    fun jsonStrToList(resultText: String, texts: List<String>): List<String> {
        val normalized = LlmTranslationSupport.normalizeLlmJsonText(resultText)
        return try {
            jsonToTextsWithIndex(normalized, texts)
        } catch (e: Exception) {
            val repairedJson = jsonRepair(normalized)
            if (!LlmTranslationSupport.isValidRepairedJsonContainer(repairedJson)) {
                throw e
            }
            logger.warn("json repair, result:$repairedJson, origin:$resultText")
            jsonToTextsWithIndex(repairedJson, texts)
        }
    }

    /**
     * Get the first non-loopback IPv4 address of the local host.
     */
    fun getLocalIpAddress(): String? {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            for (networkInterface in interfaces) {
                val addresses = networkInterface.inetAddresses
                for (address in addresses) {
                    if (!address.isLoopbackAddress && address is InetAddress) {
                        val hostAddress = address.hostAddress
                        if (hostAddress.indexOf(':') < 0) {
                            return hostAddress
                        }
                    }
                }
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return null
    }

}
