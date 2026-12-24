package one.meshcore.cli

object CLICompletionConsumer {
    fun ghostSuffix(input: String, suggestions: List<String>): String {
        val first = suggestions.firstOrNull() ?: return ""

        val lastPart = input.split(" ").last()

        return if (first.lowercase().startsWith(lastPart.lowercase())) {
            first.substring(lastPart.length)
        } else {
            ""
        }
    }

    fun applyCompletion(input: String, suggestion: String): String {
        val parts = input.split(" ")
        return if (parts.size <= 1) {
            "$suggestion "
        } else {
            (parts.dropLast(1) + suggestion).joinToString(" ") + " "
        }
    }

    fun nextTabIndex(currentIndex: Int?, count: Int): Int = if (currentIndex != null) (currentIndex + 1) % count else 0
}
