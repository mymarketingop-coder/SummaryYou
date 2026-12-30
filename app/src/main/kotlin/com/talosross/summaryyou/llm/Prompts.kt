package com.talosross.summaryyou.llm

import ai.koog.prompt.dsl.Prompt
import kotlinx.serialization.Serializable

enum class SummaryLength {
    SHORT, MEDIUM, LONG
}

/** What each length means; said last, so that it wins over the downloaded prompt. */
internal fun lengthRule(length: SummaryLength) = when (length) {
    SummaryLength.SHORT -> "Keep it short: 150 to 250 words, only the essential."
    SummaryLength.MEDIUM -> "Write 600 to 900 words, with headings, covering all the main points."
    SummaryLength.LONG -> "Write a long, detailed and explanatory summary. Follow the order of the content and " +
        "explain every idea so that someone who has not read or seen it understands it fully, with the reasons, " +
        "examples, names, dates and figures. Do not compress: at least 2000 words when the content allows it."
}

@Serializable
data class PromptConfig(
    val template: String,
    val lengthInstructions: Map<String, String>,
    val languageInstruction: LanguageInstructionConfig,
)

@Serializable
data class LanguageInstructionConfig(
    val useContentLanguage: String,
    val useAppLanguage: String,
)

fun createSummarizationPrompt(
    config: PromptConfig,
    length: SummaryLength,
    useContentLanguage: Boolean,
    appLanguage: String,
): Prompt {
    val lengthInstruction = config.lengthInstructions[length.name]
        ?: config.lengthInstructions[SummaryLength.MEDIUM.name]
        ?: ""

    val languageInstruction = if (useContentLanguage) {
        config.languageInstruction.useContentLanguage
    } else {
        config.languageInstruction.useAppLanguage.replace("{{APP_LANGUAGE}}", appLanguage)
    }

    val promptText = config.template
        .replace("{{LENGTH_INSTRUCTION}}", lengthInstruction)
        .replace("{{LANGUAGE_INSTRUCTION}}", languageInstruction)

    return Prompt.build("summarizer-prompt") {
        system("$promptText\n\nThis rule about length replaces any other: ${lengthRule(length)}")
    }
}