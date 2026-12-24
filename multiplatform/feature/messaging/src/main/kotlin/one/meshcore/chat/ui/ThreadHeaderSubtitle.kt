package one.meshcore.chat.ui

import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.channel.ChannelFloodScopeResolver
import one.meshcore.channel.FloodScope
import one.meshcore.channel.ResolvedFloodScope
import one.meshcore.contact.isFloodRouted
import one.meshcore.contact.pathHopCount
import one.meshcore.contact.ui.hopCountPhrase
import one.meshcore.ui.formatTemplate

internal sealed interface ThreadHeaderSubtitle {
    data object None : ThreadHeaderSubtitle

    data class Region(val name: String, val isDeviceDefault: Boolean) : ThreadHeaderSubtitle

    data object FloodRouting : ThreadHeaderSubtitle

    data class Direct(val hops: Int) : ThreadHeaderSubtitle
}

internal fun threadHeaderSubtitle(
    channel: ChannelDto?,
    contact: ContactDto?,
    deviceDefaultFloodScopeName: String?,
): ThreadHeaderSubtitle = when {
    channel != null -> channelRegionSubtitle(channel, deviceDefaultFloodScopeName)
    contact == null -> ThreadHeaderSubtitle.None
    contact.isFloodRouted -> ThreadHeaderSubtitle.FloodRouting
    else -> ThreadHeaderSubtitle.Direct(contact.pathHopCount)
}

private fun channelRegionSubtitle(channel: ChannelDto, deviceDefaultFloodScopeName: String?): ThreadHeaderSubtitle {
    val regionName = effectiveConversationRegionName(channel, deviceDefaultFloodScopeName)
        ?: return ThreadHeaderSubtitle.None
    return ThreadHeaderSubtitle.Region(regionName, isDeviceDefault = regionName == deviceDefaultFloodScopeName)
}

internal fun effectiveConversationRegionName(channel: ChannelDto?, deviceDefaultFloodScopeName: String?): String? {
    val defaultName = deviceDefaultFloodScopeName?.trim()?.takeIf { it.isNotEmpty() }
    if (channel == null) return defaultName
    val resolved = ChannelFloodScopeResolver.resolve(
        channelFloodScope = channel.floodScope,
        deviceDefaultFloodScopeName = defaultName,
        supportsUnscopedFloodSend = false,
    )
    return ((resolved as? ResolvedFloodScope.Scope)?.scope as? FloodScope.Region)?.name
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
}

internal fun directConnectionStatus(
    hops: Int,
    singularHop: String,
    hopTemplate: String,
    countedTemplate: String,
): String {
    val phrase = hopCountPhrase(hops, singularHop, hopTemplate)
    val filledHop = formatTemplate(hopTemplate, listOf(hops))
    if (hopTemplate.isNotEmpty() && phrase != filledHop) {
        val replaced = countedTemplate.replace(hopTemplate, phrase)
        if (replaced != countedTemplate) return replaced
    }
    return formatTemplate(countedTemplate, listOf(hops))
}
