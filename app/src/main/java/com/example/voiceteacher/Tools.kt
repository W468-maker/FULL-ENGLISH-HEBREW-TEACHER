package com.example.voiceteacher

import org.json.JSONArray
import org.json.JSONObject

/** הכלים ש-Gemini יכול להפעיל בזמן שיחה כדי לתעד מילים, טעויות ופרופיל. */
object Tools {
    private fun prop(type: String, desc: String) =
        JSONObject().put("type", type).put("description", desc)

    private fun fn(name: String, desc: String, props: JSONObject, required: List<String>): JSONObject =
        JSONObject()
            .put("name", name)
            .put("description", desc)
            .put(
                "parameters",
                JSONObject()
                    .put("type", "OBJECT")
                    .put("properties", props)
                    .put("required", JSONArray(required))
            )

    fun declarations(): JSONArray {
        val decls = JSONArray()
        decls.put(
            fn(
                "save_word",
                "Call whenever you teach the learner a new English word or phrase, or she asks what one means. " +
                    "It saves the word to her vocabulary and shows it on her screen.",
                JSONObject()
                    .put("word", prop("STRING", "The English word or short phrase"))
                    .put("hebrew", prop("STRING", "Its meaning in Hebrew"))
                    .put("example", prop("STRING", "A short natural example sentence in English")),
                listOf("word", "hebrew")
            )
        )
        decls.put(
            fn(
                "word_review",
                "Call after you quiz the learner on a word from her review list, to record whether she remembered or used it correctly.",
                JSONObject()
                    .put("word", prop("STRING", "The English word that was reviewed"))
                    .put("remembered", prop("BOOLEAN", "True if she knew or used it correctly, false otherwise")),
                listOf("word", "remembered")
            )
        )
        decls.put(
            fn(
                "save_mistake",
                "Call for an important or repeated mistake the learner made. Do not log tiny slips.",
                JSONObject()
                    .put("wrong", prop("STRING", "What she said, as close to exact as possible"))
                    .put("right", prop("STRING", "The natural correct version"))
                    .put(
                        "category",
                        prop("STRING", "One of: grammar, vocabulary, word order, preposition, pronunciation, unnatural phrasing")
                    ),
                listOf("wrong", "right")
            )
        )
        decls.put(
            fn(
                "set_profile",
                "Save a fact about the learner. Use key 'level' for your CEFR estimate (A1, A2, B1, B2, C1 or C2), " +
                    "'interests' for topics she likes, 'goals' for why she is learning, 'notes' for anything else worth remembering.",
                JSONObject()
                    .put("key", prop("STRING", "level, interests, goals or notes"))
                    .put("value", prop("STRING", "The value to remember")),
                listOf("key", "value")
            )
        )
        return JSONArray().put(JSONObject().put("functionDeclarations", decls))
    }
}
