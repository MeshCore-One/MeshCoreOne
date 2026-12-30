package one.meshcore.chat

import one.meshcore.backup.MessageContent
import one.meshcore.backup.MessageDto
import one.meshcore.backup.MessagePayloadKind
import one.meshcore.backup.ReactionSummary
import one.meshcore.mcoimg.MCOImageContent
import one.meshcore.meshseq.MeshSeqContent
import one.meshcore.meshseq.MeshSeqTransport
import one.meshcore.model.MessageDirection
import one.meshcore.model.MessageStatus
import one.meshcore.model.Uuid
import one.meshcore.model.toLowercaseHex
import one.meshcore.testing.chat.ChatFixtures
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MessageFragmentBuilderTest {
    private fun message(
        text: String = "hello",
        direction: MessageDirection = MessageDirection.OUTGOING,
        status: MessageStatus = MessageStatus.DM_SENT,
    ): MessageDto = ChatFixtures.message(text = text, direction = direction, status = status)

    private fun inputs(id: Uuid): MessageBuildInputs = MessageBuildInputs(
        messageID = id,
        baseColor = BaseColorSlot.INCOMING,
        senderResolution = NodeNameResolution(displayName = "Sender", matchKind = NodeNameMatchKind.EXACT),
        showTimestamp = false,
        showDirectionGap = false,
        showSenderName = false,
        showNewMessagesDivider = false,
    )

    @Suppress("LongParameterList")
    private fun richInputs(
        id: Uuid,
        previewState: PreviewLoadState = PreviewLoadState.IDLE,
        loadedPreview: LinkPreviewDataDto? = null,
        cachedURL: String? = null,
        isInlineImageURL: Boolean = false,
        hasInlineImageRef: Boolean = false,
        hasPreviewImageRef: Boolean = false,
        hasPreviewIconRef: Boolean = false,
        imageIsGIF: Boolean = false,
        mapPreviewLatitude: Double? = null,
        mapPreviewLongitude: Double? = null,
        isMapPreviewReady: Boolean = false,
    ): MessageBuildInputs = inputs(id).copy(
        previewState = previewState,
        loadedPreview = loadedPreview,
        cachedURL = cachedURL,
        isInlineImageURL = isInlineImageURL,
        hasInlineImageRef = hasInlineImageRef,
        hasPreviewImageRef = hasPreviewImageRef,
        hasPreviewIconRef = hasPreviewIconRef,
        imageIsGIF = imageIsGIF,
        mapPreviewLatitude = mapPreviewLatitude,
        mapPreviewLongitude = mapPreviewLongitude,
        isMapPreviewReady = isMapPreviewReady,
    )

    private fun kinds(item: MessageItem): List<FragmentKind> = item.content.map(::kindOf)

    private enum class FragmentKind {
        TEXT,
        INLINE_IMAGE,
        MCO_IMAGE,
        MESH_SEQ,
        LINK_PREVIEW,
        MAP_PREVIEW,
        MALWARE_WARNING,
        REACTION_SUMMARY,
    }

    private fun kindOf(fragment: MessageFragment): FragmentKind = when (fragment) {
        is MessageFragment.Text -> FragmentKind.TEXT
        is MessageFragment.InlineImage -> FragmentKind.INLINE_IMAGE
        is MessageFragment.McoImage -> FragmentKind.MCO_IMAGE
        is MessageFragment.MeshSeq -> FragmentKind.MESH_SEQ
        is MessageFragment.LinkPreview -> FragmentKind.LINK_PREVIEW
        is MessageFragment.MapPreview -> FragmentKind.MAP_PREVIEW
        is MessageFragment.MalwareWarning -> FragmentKind.MALWARE_WARNING
        is MessageFragment.ReactionSummary -> FragmentKind.REACTION_SUMMARY
    }

    @Suppress("LongParameterList")
    private fun env(
        currentUserName: String = "Me",
        showIncomingSendTime: Boolean = false,
        previewsEnabled: Boolean = false,
        showMapPreviews: Boolean = true,
        isDark: Boolean = false,
        autoPlayGIFs: Boolean = true,
    ): EnvInputs = EnvInputs(
        currentUserName = currentUserName,
        showIncomingSendTime = showIncomingSendTime,
        previewsEnabled = previewsEnabled,
        showMapPreviews = showMapPreviews,
        isDark = isDark,
        autoPlayGIFs = autoPlayGIFs,
    )

    private companion object {
        const val IMAGE_URL = "https://example.com/cat.jpg"
        const val PAGE_URL = "https://example.com/page"
        const val LEGACY_URL = "https://example.com"
    }

    @Test
    fun `plain text produces a single text fragment`() {
        val message = message(text = "hello")
        val item = MessageFragmentBuilder.makeItem(message, inputs(message.id), env())

        assertEquals(1, item.content.size)
        val fragment = item.content[0]
        assertTrue(fragment is MessageFragment.Text)
        assertEquals("hello", (fragment as MessageFragment.Text).payload.raw)
        assertNull(fragment.payload.formattedText)
    }

    @Test
    fun `text payload carries direction color and current user name`() {
        val message = message(direction = MessageDirection.OUTGOING)
        val custom = inputs(message.id).copy(baseColor = BaseColorSlot.OUTGOING)
        val item = MessageFragmentBuilder.makeItem(message, custom, env(currentUserName = "Alice"))

        val payload = (item.content[0] as MessageFragment.Text).payload
        assertEquals(BaseColorSlot.OUTGOING, payload.baseColor)
        assertTrue(payload.isOutgoing)
        assertEquals("Alice", payload.currentUserName)
    }

    @Test
    fun `same inputs produce equal items and equal hashes`() {
        val message = message()
        val a = MessageFragmentBuilder.makeItem(message, inputs(message.id), env())
        val b = MessageFragmentBuilder.makeItem(message, inputs(message.id), env())

        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun `envelope captures identity direction and mention flags`() {
        val message = message().copy(containsSelfMention = true, mentionSeen = true)
        val item = MessageFragmentBuilder.makeItem(message, inputs(message.id), env())

        assertEquals(message.id, item.envelope.messageID)
        assertTrue(item.envelope.isOutgoing)
        assertTrue(item.envelope.containsSelfMention)
        assertTrue(item.envelope.mentionSeen)
    }

    @Test
    fun `envelope senderName comes from the resolution display name`() {
        val message = message()
        val resolved = inputs(message.id).copy(
            senderResolution = NodeNameResolution(displayName = "Bravo", matchKind = NodeNameMatchKind.EXACT),
        )
        val item = MessageFragmentBuilder.makeItem(message, resolved, env())

        assertEquals("Bravo", item.envelope.senderName)
        assertEquals(NodeNameMatchKind.EXACT, item.envelope.senderResolution.matchKind)
    }

    @Test
    fun `envelope date is the send time not the drain time`() {
        val sendTime = 1_700_000_000L
        val drainTime = sendTime + 3 * 24 * 60 * 60.0
        val message = ChatFixtures.message(timestamp = sendTime, createdAt = drainTime)
        val item = MessageFragmentBuilder.makeItem(message, inputs(message.id), env())

        assertEquals(sendTime.toDouble(), item.envelope.dateEpochSeconds)
        assertNotEquals(message.createdAt, item.envelope.dateEpochSeconds)
    }

    @Test
    fun `envelope hasFailed reflects failed status only`() {
        val failed = MessageFragmentBuilder.makeItem(
            message(status = MessageStatus.DM_FAILED),
            inputs(ChatFixtures.freshUuid()),
            env(),
        )
        val sentMessage = message(status = MessageStatus.DM_SENT)
        val sent = MessageFragmentBuilder.makeItem(sentMessage, inputs(sentMessage.id), env())

        assertTrue(failed.envelope.hasFailed)
        assertTrue(!sent.envelope.hasFailed)
    }

    @Test
    fun `footer captures repeat and retry counters and outgoing status row`() {
        val message = message().copy(heardRepeats = 3, retryAttempt = 2, maxRetryAttempts = 5, sendCount = 4)
        val item = MessageFragmentBuilder.makeItem(message, inputs(message.id), env())

        assertEquals(3, item.footer.heardRepeats)
        assertEquals(2, item.footer.retryAttempt)
        assertEquals(5, item.footer.maxRetryAttempts)
        assertEquals(4, item.footer.sendCount)
        assertTrue(item.footer.showStatusRow)
        assertTrue(!item.footer.isChannelMessage)
    }

    @Test
    fun `footer shows corrected send time on incoming message`() {
        val corrected = 1_700_000_000L
        val message = ChatFixtures.message(
            timestamp = corrected,
            direction = MessageDirection.INCOMING,
            senderTimestamp = 100L,
            timestampCorrected = true,
        )
        val item = MessageFragmentBuilder.makeItem(message, inputs(message.id), env())

        assertEquals(corrected.toDouble(), item.footer.sendTimeToShowEpochSeconds)
        assertTrue(item.footer.sendTimeWasCorrected)
        assertTrue(!item.footer.showStatusRow)
    }

    @Test
    fun `footer shows send time regardless of the legacy showIncomingSendTime flag`() {
        val message = ChatFixtures.message(direction = MessageDirection.INCOMING)
        val on = MessageFragmentBuilder.makeItem(message, inputs(message.id), env(showIncomingSendTime = true))
        val off = MessageFragmentBuilder.makeItem(message, inputs(message.id), env(showIncomingSendTime = false))
        assertEquals(message.senderDateEpochSeconds, on.footer.sendTimeToShowEpochSeconds)
        assertEquals(message.senderDateEpochSeconds, off.footer.sendTimeToShowEpochSeconds)
    }

    @Test
    fun `footer shows send time on outgoing messages`() {
        val message = message(direction = MessageDirection.OUTGOING)
        val item = MessageFragmentBuilder.makeItem(message, inputs(message.id), env())
        assertEquals(message.senderDateEpochSeconds, item.footer.sendTimeToShowEpochSeconds)
    }

    @Test
    fun `grouping flags are carried from the build inputs`() {
        val message = message()
        val grouping = inputs(message.id).copy(
            showTimestamp = true,
            showDirectionGap = true,
            showSenderName = true,
            showNewMessagesDivider = true,
            showDayDivider = true,
        )
        val item = MessageFragmentBuilder.makeItem(message, grouping, env())

        assertEquals(GroupingFlags(true, true, true, true, true), item.grouping)
    }

    @Test
    fun `shouldRequestPreviewFetch is false and previewFetchTaskID null in W2`() {
        val message = message()
        val item = MessageFragmentBuilder.makeItem(message, inputs(message.id), env())
        assertTrue(!item.shouldRequestPreviewFetch)
        assertNull(item.previewFetchTaskID)
    }

    @Test
    fun `a changed message field changes the item`() {
        val id = ChatFixtures.freshUuid()
        val base = ChatFixtures.message(id = id, status = MessageStatus.DM_SENT)
        val variants = listOf(
            base.copy(heardRepeats = 3),
            base.copy(retryAttempt = 1),
            base.copy(maxRetryAttempts = 5),
            base.copy(status = MessageStatus.DM_DELIVERED),
            base.copy(containsSelfMention = true),
            base.copy(containsSelfMention = true, mentionSeen = true),
            base.copy(sendCount = 9),
            base.copy(text = "changed"),
        )
        val baseItem = MessageFragmentBuilder.makeItem(base, inputs(id), env())
        for (variant in variants) {
            val item = MessageFragmentBuilder.makeItem(variant, inputs(id), env())
            assertNotEquals(baseItem, item, "changing a message field must change the item")
            assertNotEquals(baseItem.hashCode(), item.hashCode())
        }
    }

    @Test
    fun `reaction summary appears after the text fragment`() {
        val message = message(text = "hi").copy(reactionSummary = "👍:1")
        val item = MessageFragmentBuilder.makeItem(message, inputs(message.id), env())

        assertEquals(2, item.content.size)
        assertTrue(item.content[0] is MessageFragment.Text)
        val reaction = item.content[1]
        assertTrue(reaction is MessageFragment.ReactionSummary)
        assertEquals("👍:1", (reaction as MessageFragment.ReactionSummary).summary)
    }

    @Test
    fun `an empty reaction summary produces no reaction fragment`() {
        val message = message(text = "hi").copy(reactionSummary = "")
        val item = MessageFragmentBuilder.makeItem(message, inputs(message.id), env())
        assertEquals(listOf(FragmentKind.TEXT), kinds(item))
    }

    @Test
    fun `adding a reaction flips the item hash`() {
        val id = ChatFixtures.freshUuid()
        val without = message(text = "hi").copy(id = id)
        val with = message(text = "hi").copy(id = id, reactionSummary = "👍:1")
        val a = MessageFragmentBuilder.makeItem(without, inputs(id), env())
        val b = MessageFragmentBuilder.makeItem(with, inputs(id), env())

        assertNotEquals(a, b)
        assertNotEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun `preview routing gates inline images link previews and malware warnings`() {
        val cases = listOf(
            Triple(
                Triple("https://bad.example", true, PreviewLoadState.MALWARE_WARNING),
                true,
                listOf(FragmentKind.TEXT, FragmentKind.MALWARE_WARNING),
            ),
            Triple(
                Triple(IMAGE_URL, true, PreviewLoadState.IDLE),
                true,
                listOf(FragmentKind.TEXT, FragmentKind.INLINE_IMAGE),
            ),
            Triple(Triple(IMAGE_URL, true, PreviewLoadState.IDLE), false, listOf(FragmentKind.TEXT)),
            Triple(Triple(PAGE_URL, false, PreviewLoadState.IDLE), false, listOf(FragmentKind.TEXT)),
            Triple(
                Triple(PAGE_URL, false, PreviewLoadState.IDLE),
                true,
                listOf(FragmentKind.TEXT, FragmentKind.LINK_PREVIEW),
            ),
            Triple(
                Triple(IMAGE_URL, false, PreviewLoadState.IDLE),
                true,
                listOf(FragmentKind.TEXT, FragmentKind.LINK_PREVIEW),
            ),
        )
        for ((input, enabled, expected) in cases) {
            val (url, isInline, state) = input
            val msg = message(text = "see")
            val item = MessageFragmentBuilder.makeItem(
                msg,
                richInputs(msg.id, previewState = state, cachedURL = url, isInlineImageURL = isInline),
                env(previewsEnabled = enabled),
            )
            assertEquals(expected, kinds(item), "url=$url inline=$isInline enabled=$enabled")
        }

        val disabledMsg = message(text = "see")
        val disabledItem = MessageFragmentBuilder.makeItem(
            disabledMsg,
            richInputs(
                disabledMsg.id,
                previewState = PreviewLoadState.DISABLED,
                cachedURL = IMAGE_URL,
                isInlineImageURL = true,
            ),
            env(previewsEnabled = true),
        )
        val inline = disabledItem.content.first { it is MessageFragment.InlineImage } as MessageFragment.InlineImage
        assertEquals(InlineImage.LoadState.Disabled(IMAGE_URL), inline.image.state)

        val locMalware = message(text = "click me at 37.7749, -122.4194")
        val locItem = MessageFragmentBuilder.makeItem(
            locMalware,
            richInputs(
                locMalware.id,
                previewState = PreviewLoadState.MALWARE_WARNING,
                cachedURL = "https://bad.example",
                mapPreviewLatitude = 37.7749,
                mapPreviewLongitude = -122.4194,
            ),
            env(),
        )
        assertEquals(listOf(FragmentKind.TEXT, FragmentKind.MALWARE_WARNING, FragmentKind.MAP_PREVIEW), kinds(locItem))
    }

    @Test
    fun `legacy link preview surfaces with persisted fields when state is idle`() {
        val message = message(text = "see").copy(linkPreviewURL = LEGACY_URL, linkPreviewTitle = "Example")
        val richInputs = richInputs(message.id, previewState = PreviewLoadState.IDLE)
        val item = MessageFragmentBuilder.makeItem(message, richInputs, env(previewsEnabled = true))

        val state = (item.content.last() as MessageFragment.LinkPreview).state
        val mode = state.mode
        assertTrue(mode is LinkPreviewFragmentState.Mode.Legacy)
        mode as LinkPreviewFragmentState.Mode.Legacy
        assertEquals(LEGACY_URL, mode.url)
        assertEquals("Example", mode.title)
    }

    @Test
    fun `legacy link preview carries image reference when inputs say so`() {
        val message = message(text = "see").copy(linkPreviewURL = LEGACY_URL, linkPreviewTitle = "Example")
        val richInputs = richInputs(message.id, previewState = PreviewLoadState.IDLE, hasPreviewImageRef = true)
        val item = MessageFragmentBuilder.makeItem(message, richInputs, env(previewsEnabled = true))

        val state = (item.content.last() as MessageFragment.LinkPreview).state
        val mode = state.mode as LinkPreviewFragmentState.Mode.Legacy
        assertEquals(ImageReference(message.id, ImageReference.Role.LINK_PREVIEW_IMAGE), mode.image)
    }

    @Test
    fun `shouldRequestPreviewFetch is true on idle with URL and no legacy fields`() {
        val message = message(text = "hi")
        val richInputs = richInputs(message.id, previewState = PreviewLoadState.IDLE, cachedURL = LEGACY_URL)
        val item = MessageFragmentBuilder.makeItem(message, richInputs, env())
        assertTrue(item.shouldRequestPreviewFetch)
    }

    @Test
    fun `shouldRequestPreviewFetch is false on legacy message`() {
        val message = message(text = "hi").copy(linkPreviewURL = LEGACY_URL)
        val richInputs = richInputs(message.id, previewState = PreviewLoadState.IDLE, cachedURL = LEGACY_URL)
        val item = MessageFragmentBuilder.makeItem(message, richInputs, env())
        assertTrue(!item.shouldRequestPreviewFetch)
    }

    @Test
    fun `preview fetch task id is distinct per fetch-wanting message`() {
        val messageA = message(text = "see $LEGACY_URL")
        val messageB = message(text = "also $LEGACY_URL")
        val itemA = MessageFragmentBuilder.makeItem(
            messageA,
            richInputs(messageA.id, previewState = PreviewLoadState.IDLE, cachedURL = LEGACY_URL),
            env(previewsEnabled = true),
        )
        val itemB = MessageFragmentBuilder.makeItem(
            messageB,
            richInputs(messageB.id, previewState = PreviewLoadState.IDLE, cachedURL = LEGACY_URL),
            env(previewsEnabled = true),
        )

        assertTrue(itemA.shouldRequestPreviewFetch)
        assertTrue(itemB.shouldRequestPreviewFetch)
        assertEquals(itemA.id, itemA.previewFetchTaskID)
        assertEquals(itemB.id, itemB.previewFetchTaskID)
        assertNotEquals(itemA.previewFetchTaskID, itemB.previewFetchTaskID)
    }

    @Test
    fun `preview fetch task id is null when no fetch is wanted`() {
        val message = message(text = "hi")
        val idle = MessageFragmentBuilder.makeItem(
            message,
            richInputs(message.id, previewState = PreviewLoadState.IDLE, cachedURL = LEGACY_URL),
            env(previewsEnabled = true),
        )
        val loading = MessageFragmentBuilder.makeItem(
            message,
            richInputs(message.id, previewState = PreviewLoadState.LOADING, cachedURL = LEGACY_URL),
            env(previewsEnabled = true),
        )
        val noURL = MessageFragmentBuilder.makeItem(
            message,
            richInputs(message.id, previewState = PreviewLoadState.IDLE, cachedURL = null),
            env(previewsEnabled = true),
        )

        assertEquals(message.id, idle.previewFetchTaskID)
        assertNull(loading.previewFetchTaskID)
        assertNull(noURL.previewFetchTaskID)
    }

    @Test
    fun `previewState change flips the item hash`() {
        val message = message(text = "hi")
        val idle = MessageFragmentBuilder.makeItem(
            message,
            richInputs(message.id, previewState = PreviewLoadState.IDLE, cachedURL = LEGACY_URL),
            env(previewsEnabled = true),
        )
        val loaded = MessageFragmentBuilder.makeItem(
            message,
            richInputs(message.id, previewState = PreviewLoadState.LOADED, cachedURL = LEGACY_URL),
            env(previewsEnabled = true),
        )
        assertNotEquals(idle.hashCode(), loaded.hashCode())
    }

    @Test
    fun `loadedPreview change flips the item hash`() {
        val message = message(text = "hi")
        val preview = LinkPreviewDataDto(url = LEGACY_URL, title = "Example", fetchedAtEpochSeconds = 1_700_000_000.0)
        val without = MessageFragmentBuilder.makeItem(
            message,
            richInputs(message.id, previewState = PreviewLoadState.LOADED, cachedURL = LEGACY_URL),
            env(previewsEnabled = true),
        )
        val withInputs = richInputs(
            message.id,
            previewState = PreviewLoadState.LOADED,
            cachedURL = LEGACY_URL,
            loadedPreview = preview,
        )
        val with = MessageFragmentBuilder.makeItem(message, withInputs, env(previewsEnabled = true))
        assertNotEquals(without.hashCode(), with.hashCode())
    }

    @Test
    fun `a coordinate in build inputs emits a mapPreview fragment`() {
        val message = message(text = "Meet at 37.7749, -122.4194")
        val richInputs = richInputs(
            message.id,
            mapPreviewLatitude = 37.7749,
            mapPreviewLongitude = -122.4194,
            isMapPreviewReady = true,
        )
        val item = MessageFragmentBuilder.makeItem(message, richInputs, env(isDark = true))

        val state = (item.content.last() as MessageFragment.MapPreview).state
        assertEquals(37.7749, state.latitude)
        assertEquals(-122.4194, state.longitude)
        assertTrue(state.isDark)
        assertTrue(state.isReady)
    }

    @Test
    fun `map preview appearance can oppose message chrome`() {
        val message = message(text = "Meet at 37.7749, -122.4194")
        val inputs = richInputs(
            message.id,
            mapPreviewLatitude = 37.7749,
            mapPreviewLongitude = -122.4194,
            isMapPreviewReady = true,
        )
        for (mapDark in listOf(false, true)) {
            val environment = env(isDark = !mapDark).copy(mapBasemapIsDark = mapDark)
            val item = MessageFragmentBuilder.makeItem(message, inputs, environment)
            val state = (item.content.last() as MessageFragment.MapPreview).state
            assertEquals(mapDark, state.isDark)
            assertEquals(!mapDark, environment.isDark)
        }
    }

    @Test
    fun `no coordinate means no mapPreview fragment`() {
        val message = message(text = "no coordinates here")
        val item = MessageFragmentBuilder.makeItem(message, richInputs(message.id), env())
        assertTrue(item.content.none { it is MessageFragment.MapPreview })
    }

    @Test
    fun `map preview is skipped when the privacy gate is off`() {
        val message = message(text = "Meet at 37.7749, -122.4194")
        val richInputs = richInputs(
            message.id,
            mapPreviewLatitude = 37.7749,
            mapPreviewLongitude = -122.4194,
        )
        val item = MessageFragmentBuilder.makeItem(message, richInputs, env(showMapPreviews = false))
        assertTrue(item.content.none { it is MessageFragment.MapPreview })
    }

    @Test
    fun `mcoimg emits image and reaction fragments without preview fetch or corrected time on clockless datagram`() {
        val mcoText = "im3:g/5WjAL`NA"
        val message = message(
            text = mcoText,
            direction = MessageDirection.INCOMING,
            status = MessageStatus.Received,
        ).copy(
            channelID = ChatFixtures.CHANNEL,
            senderNodeName = "Alice",
            reactionSummary = "👍:1",
            reactionSummaries = listOf(ReactionSummary("👍", 1)),
            timestampCorrected = true,
            senderTimestamp = 0L,
            payloadKind = MessagePayloadKind.MCO_IMAGE,
            hasWireSendTime = false,
        )
        val inputs = richInputs(
            message.id,
            previewState = PreviewLoadState.IDLE,
            cachedURL = "https://example.com",
        )
        val item = MessageFragmentBuilder.makeItem(message, inputs, env(previewsEnabled = true))

        assertEquals(listOf(FragmentKind.MCO_IMAGE, FragmentKind.REACTION_SUMMARY), kinds(item))
        val imageFragment = assertIs<MessageFragment.McoImage>(item.content.first())
        assertIs<MCOImageContent.Raster>(imageFragment.content)
        assertFalse(item.shouldRequestPreviewFetch)
        assertFalse(item.footer.sendTimeWasCorrected)
    }

    @Test
    fun `pure and mixed sq1 sequences emit MeshSeq fragments and control preview fetch`() {
        val ringtone = "sq1:#fKAyc7W0pXd1Em&+\"uJPY\""
        val pureMsg = message(
            text = ringtone,
            direction = MessageDirection.INCOMING,
            status = MessageStatus.Received,
        ).copy(
            channelID = ChatFixtures.CHANNEL,
            senderNodeName = "Alice",
            reactionSummary = "🎶:1",
            reactionSummaries = listOf(ReactionSummary("🎶", 1)),
            senderTimestamp = 0L,
            payloadKind = MessagePayloadKind.MESH_SEQ,
            hasWireSendTime = false,
            deduplicationKey = "${DeduplicationKey.CHANNEL_PREFIX}1-${DeduplicationKey.CHANNEL_MESH_SEQ_MARKER}-" +
                MeshSeqTransport.dataField(ringtone, senderName = "Alice", sendTime = 0L).toLowercaseHex(),
        )
        val pureInputs = buildInputsForMessage(
            message = pureMsg,
            flags = DisplayFlags(
                showTimestamp = true,
                showDirectionGap = false,
                showSenderName = true,
                showDayDivider = false,
            ),
            dividerMessageID = null,
            resolveSender = SenderNameResolver { NodeNameResolution("Alice", NodeNameMatchKind.EXACT) },
            context = MessageBuildContext(envInputs = env(previewsEnabled = true)),
        )
        val pureItem = MessageFragmentBuilder.makeItem(pureMsg, pureInputs, env(previewsEnabled = true))
        assertEquals(listOf(FragmentKind.MESH_SEQ, FragmentKind.REACTION_SUMMARY), kinds(pureItem))
        assertIs<MeshSeqContent.Sequence>(assertIs<MessageFragment.MeshSeq>(pureItem.content[0]).content)
        assertFalse(pureItem.shouldRequestPreviewFetch)
        assertTrue(pureMsg.isDatagramMeshSeq)
        assertFalse(pureMsg.hasWireSendTime)

        val mixedMsg = message(text = "Check https://example.com and $ringtone")
        val mixedInputs = buildInputsForMessage(
            message = mixedMsg,
            flags = DisplayFlags(
                showTimestamp = true,
                showDirectionGap = false,
                showSenderName = false,
                showDayDivider = false,
            ),
            dividerMessageID = null,
            resolveSender = SenderNameResolver { NodeNameResolution("Me", NodeNameMatchKind.EXACT) },
            context = MessageBuildContext(envInputs = env(previewsEnabled = true)),
        )
        val mixedItem = MessageFragmentBuilder.makeItem(mixedMsg, mixedInputs, env(previewsEnabled = true))
        assertEquals(
            listOf(FragmentKind.TEXT, FragmentKind.MESH_SEQ, FragmentKind.LINK_PREVIEW),
            kinds(mixedItem),
        )
        val proseFragment = assertIs<MessageFragment.Text>(mixedItem.content[0])
        assertEquals("Check https://example.com and", proseFragment.payload.raw)
        assertTrue(mixedItem.shouldRequestPreviewFetch)

        val preview = renderConversationPreviewText(
            rawText = "Listen $ringtone",
            mcoImagePreviewLabel = { "Image" },
            meshSeqPreviewLabel = { "Music sequence" },
        )
        assertEquals("Listen ♪ Music sequence", preview)
        assertEquals(
            "Music sequence",
            renderConversationPreviewText(
                rawText = ringtone,
                mcoImagePreviewLabel = { "Image" },
                meshSeqPreviewLabel = { "Music sequence" },
            ),
        )

        val errorText = ChatErrorMessages.developerEnglish()
            .userFacing(MessageServiceException.ChannelDataUnsupported(), otherwise = "fallback")
        assertEquals("This image needs radio firmware 1.15 or later.", errorText)
        assertEquals(1, ChatMessageActionDetails.lines(pureMsg).count { it is ChatMessageActionDetails.Line.MeshSeq })
    }

    @Test
    fun `hasInlineMedia false fast path skips media decoding while binary MessageContent decodes bytes`() {
        val plainWithPrefixLookalike = message(text = "im3:g/5WjAL`NA").copy(
            hasInlineMedia = false,
            content = MessageContent.Text("im3:g/5WjAL`NA", hasInlineMedia = false),
        )
        val plainInputs = buildInputsForMessage(
            message = plainWithPrefixLookalike,
            flags = DisplayFlags(true, false, false, false),
            dividerMessageID = null,
            resolveSender = SenderNameResolver { NodeNameResolution("Me", NodeNameMatchKind.EXACT) },
        )
        val plainItem = MessageFragmentBuilder.makeItem(plainWithPrefixLookalike, plainInputs, env())
        assertEquals(listOf(FragmentKind.TEXT), kinds(plainItem))
        assertEquals(
            "im3:g/5WjAL`NA",
            renderConversationPreviewText(plainWithPrefixLookalike) { "Image" },
        )
    }
}
