package dev.lacia.server

import java.util.UUID

fun main() {
    val port = System.getenv("LACIA_SERVER_PORT")?.toIntOrNull() ?: 8080

    val token = System.getenv("LACIA_SERVER_TOKEN").takeUnless { it.isNullOrBlank() }
        ?: UUID.randomUUID().toString().replace("-", "").also {
            // The one seeded device token for this run (HOSTED_LOOP_PLAN.md §5, personal mode).
            println("device token: $it")
        }

    val baseUrl = System.getenv("LACIA_MODEL_BASE_URL").orEmpty().trim()
    val model = System.getenv("LACIA_MODEL_MODEL").orEmpty().trim()
    val apiKey = System.getenv("LACIA_MODEL_API_KEY") ?: ""
    if (baseUrl.isEmpty() || model.isEmpty()) {
        System.err.println(
            "the model is not configured: set LACIA_MODEL_BASE_URL and LACIA_MODEL_MODEL" +
                " (LACIA_MODEL_API_KEY when the provider wants one), the same values the app's" +
                " language-model settings screen holds",
        )
        kotlin.system.exitProcess(1)
    }

    DecideServer(
        port = port,
        token = token,
        engine = ModelDecideEngine(OpenAiCompatibleModelClient(baseUrl = baseUrl, apiKey = apiKey, model = model)),
    ).start()
    println("decide v1 listening on :$port")
}
