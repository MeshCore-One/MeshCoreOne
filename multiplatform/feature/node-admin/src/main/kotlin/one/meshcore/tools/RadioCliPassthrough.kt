package one.meshcore.tools

import uniffi.mc1_ffi.cliShouldSendRadioCli

object RadioCliPassthrough {
    fun shouldSend(line: String): Boolean = cliShouldSendRadioCli(line, allowUnmappedVerbs = false)
}
