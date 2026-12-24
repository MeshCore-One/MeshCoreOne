package one.meshcore.ui

private val FORMAT_SPECIFIER = Regex("""%%|%(?:(\d+)\${'$'})?([ds])""")

fun formatTemplate(template: String, args: List<Any?>): String {
    var next = 0
    return FORMAT_SPECIFIER.replace(template) { match ->
        if (match.value == "%%") return@replace "%"
        val positional = match.groupValues[1]
        val index = if (positional.isEmpty()) next++ else positional.toInt() - 1
        require(index in args.indices) { "No format argument for ${match.value}" }
        args[index].toString()
    }
}
