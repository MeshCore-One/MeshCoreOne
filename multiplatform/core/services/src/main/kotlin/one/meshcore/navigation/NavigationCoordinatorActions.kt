package one.meshcore.navigation

import kotlinx.coroutines.flow.update
import one.meshcore.backup.ChannelDto
import one.meshcore.backup.ContactDto
import one.meshcore.contact.displayName
import one.meshcore.model.Uuid

fun resolveUniqueChannels(matchingIds: Collection<String>, channels: List<ChannelDto>): List<ChannelDto> {
    val wanted = matchingIds.toSet()
    val matchesById = mutableMapOf<String, MutableList<ChannelDto>>()
    for (channel in channels) {
        val id = MessageTarget(channel).id
        if (id !in wanted) continue
        matchesById.getOrPut(id) { mutableListOf() }.add(channel)
    }
    return wanted.mapNotNull { id -> matchesById[id]?.singleOrNull() }
}

fun resolveMessageTargets(
    matchingIds: Collection<String>,
    contacts: List<ContactDto>,
    channels: List<ChannelDto>,
): List<MessageTarget> {
    val wanted = matchingIds.toSet()
    val contactIds = wanted.filter { parseCompositeId(it)?.second == MessageTargetKind.CONTACT }.toSet()
    val channelIds = wanted.filter { parseCompositeId(it)?.second == MessageTargetKind.CHANNEL }
    val contactMatches = contacts.map(::MessageTarget).filter { it.id in contactIds }
    val channelMatches = resolveUniqueChannels(channelIds, channels).map(::MessageTarget)
    return contactMatches + channelMatches
}

fun buildMessageTargets(contacts: List<ContactDto>, channels: List<ChannelDto>): List<MessageTarget> {
    val contactEntities = contacts.map(::MessageTarget).sortedBy { it.displayName.lowercase() }
    val channelIds = channels.map { MessageTarget(it).id }
    val channelEntities = resolveUniqueChannels(channelIds, channels)
        .map(::MessageTarget)
        .sortedBy { it.displayName.lowercase() }
    return contactEntities + channelEntities
}

fun resolveContactTarget(token: String, contacts: List<ContactDto>, activeRadioId: Uuid? = null): ContactDto? {
    val trimmed = token.trim()
    if (trimmed.isEmpty()) return null
    val scoped = if (activeRadioId != null) contacts.filter { it.radioID == activeRadioId } else contacts
    return contactForTrimmedToken(trimmed, chatContacts(scoped))
}

private fun contactForTrimmedToken(trimmed: String, chat: List<ContactDto>): ContactDto? {
    if (parseCompositeId(trimmed) != null) return contactFromCompositeId(trimmed, chat)
    if (COMPOSITE_RADIO_ID.matches(trimmed)) {
        return chat.singleOrNull { it.id == Uuid.normalized(trimmed) }
    }
    return chat.singleOrNull { it.displayName.equals(trimmed, ignoreCase = true) }
}

private fun contactFromCompositeId(trimmed: String, chat: List<ContactDto>): ContactDto? {
    val parsed = parseCompositeId(trimmed) ?: return null
    if (parsed.second != MessageTargetKind.CONTACT) return null
    val id = resolveMessageTargets(listOf(trimmed), chat, emptyList()).singleOrNull()?.id ?: return null
    return chat.firstOrNull { MessageTarget(it).id == id }
}

fun resolveChannelTarget(token: String, channels: List<ChannelDto>, activeRadioId: Uuid? = null): ChannelDto? {
    val trimmed = token.trim()
    if (trimmed.isEmpty()) return null
    val scoped = if (activeRadioId != null) channels.filter { it.radioID == activeRadioId } else channels
    return channelForTrimmedToken(trimmed, scoped)
}

private fun channelForTrimmedToken(trimmed: String, channels: List<ChannelDto>): ChannelDto? {
    if (parseCompositeId(trimmed) != null) return channelFromCompositeId(trimmed, channels)
    if (COMPOSITE_RADIO_ID.matches(trimmed)) {
        return channels.singleOrNull { it.id == Uuid.normalized(trimmed) }
    }
    return channels.singleOrNull { it.name.equals(trimmed, ignoreCase = true) }
}

private fun channelFromCompositeId(trimmed: String, channels: List<ChannelDto>): ChannelDto? {
    val parsed = parseCompositeId(trimmed) ?: return null
    if (parsed.second != MessageTargetKind.CHANNEL) return null
    return resolveUniqueChannels(listOf(trimmed), channels).singleOrNull()
}

fun NavigationCoordinator.stageContactLink(contact: MeshCoreDeepLink.Contact) {
    pushReplacingKind(ShellSheetRoute.ConfirmAddContact(contact))
}

fun NavigationCoordinator.stageChannelLink(channel: MeshCoreDeepLink.Channel) {
    pushReplacingKind(ShellSheetRoute.JoinChannelLink(channel))
}

fun NavigationCoordinator.stageHashtagLink(rawChannelName: String) {
    pushReplacingKind(ShellSheetRoute.JoinHashtagFromMessage(rawChannelName))
}

fun NavigationCoordinator.stageSendMessage(request: MeshCoreDeepLink.SendMessage) {
    pushReplacingKind(ShellDialogRoute.SendMessageConfirm(request))
}

fun NavigationCoordinator.consumeSendMessage() {
    removeModal { it is ShellDialogRoute.SendMessageConfirm }
}

fun NavigationCoordinator.stageSendAdvert(request: MeshCoreDeepLink.SendAdvert) {
    pushReplacingKind(ShellDialogRoute.SendAdvertConfirm(request))
}

fun NavigationCoordinator.consumeSendAdvert() {
    removeModal { it is ShellDialogRoute.SendAdvertConfirm }
}

fun NavigationCoordinator.stageSharedText(text: String) {
    val normalized = text.trim()
    if (normalized.isEmpty()) return
    selectTab(AppTab.CHATS)
    pushReplacingKind(ShellSheetRoute.ShareTextPicker(normalized))
}

fun NavigationCoordinator.clearPendingMapFocus() {
    pendingMapFocusState.value = null
}

fun NavigationCoordinator.setDroppedMapPin(latitude: Double, longitude: Double) {
    droppedMapPinState.value = MapFocusRequest(latitude, longitude)
}

fun NavigationCoordinator.presentModal(route: ShellModalRoute) {
    if (route == ShellOverlayRoute.UnderlyingShell) return
    val parent = route.backParent
    modalStackState.value = if (parent != null) listOf(parent, route) else listOf(route)
}

fun NavigationCoordinator.pushModal(route: ShellModalRoute) {
    if (route == ShellOverlayRoute.UnderlyingShell) return
    modalStackState.update { stack -> stack.filterNot { it == route } + route }
}

fun NavigationCoordinator.pushReplacingKind(route: ShellModalRoute) {
    if (route == ShellOverlayRoute.UnderlyingShell) return
    modalStackState.update { stack -> stack.filterNot { it::class == route::class } + route }
}

fun NavigationCoordinator.removeModal(predicate: (ShellModalRoute) -> Boolean) {
    modalStackState.update { stack -> stack.filterNot(predicate) }
}

fun NavigationCoordinator.popModal(): Boolean {
    val stack = modalStackState.value
    if (stack.isEmpty()) return false
    modalStackState.value = stack.dropLast(1)
    return true
}

fun NavigationCoordinator.dismissModals() {
    modalStackState.value = emptyList()
}

fun NavigationCoordinator.presentOverlay(route: ShellOverlayRoute) {
    presentModal(route)
}

fun NavigationCoordinator.pushOverlay(route: ShellOverlayRoute) {
    pushModal(route)
}

fun NavigationCoordinator.dismissOverlays() {
    dismissModals()
}
