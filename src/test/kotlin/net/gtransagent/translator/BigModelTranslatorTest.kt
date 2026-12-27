package net.gtransagent.translator

import net.gtransagent.translator.base.ITranslator

class BigModelTranslatorTest : TranslatorTest() {
    override fun getTranslatorCode(): String {
        return BigModelTranslator.NAME
    }

    override fun getITranslator(): ITranslator {
        return BigModelTranslator()
    }

    override fun getTranslationEngines(): List<String> {
        return listOf("glm-5.3-flashx", "glm-5.3-flash")
    }
}
