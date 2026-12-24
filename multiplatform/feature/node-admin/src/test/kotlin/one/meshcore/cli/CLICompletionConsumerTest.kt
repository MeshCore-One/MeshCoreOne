package one.meshcore.cli

import kotlin.test.Test
import kotlin.test.assertEquals

class CLICompletionConsumerTest {

    @Test
    fun ghostSuffixIsTheRemainderOfTheFirstSuggestion() {
        assertEquals("p", CLICompletionConsumer.ghostSuffix("hel", listOf("help")))
    }

    @Test
    fun ghostSuffixCompletesTheFinalArgumentToken() {
        assertEquals("st", CLICompletionConsumer.ghostSuffix("session li", listOf("list", "local")))
    }

    @Test
    fun ghostSuffixIsWholeSuggestionAfterTrailingSpace() {
        assertEquals("list", CLICompletionConsumer.ghostSuffix("session ", listOf("list", "local")))
    }

    @Test
    fun ghostSuffixIsEmptyWhenNoSuggestions() {
        assertEquals("", CLICompletionConsumer.ghostSuffix("hel", emptyList()))
    }

    @Test
    fun ghostSuffixIsEmptyWhenFirstSuggestionDoesNotExtendLastToken() {
        assertEquals("", CLICompletionConsumer.ghostSuffix("login z", listOf("Alpha")))
    }

    @Test
    fun ghostSuffixMatchesCaseInsensitively() {
        assertEquals("p", CLICompletionConsumer.ghostSuffix("HEL", listOf("help")))
    }

    @Test
    fun applyCompletionOnSingleTokenAppendsTrailingSpace() {
        assertEquals("help ", CLICompletionConsumer.applyCompletion("hel", "help"))
    }

    @Test
    fun applyCompletionReplacesFinalArgumentToken() {
        assertEquals("session list ", CLICompletionConsumer.applyCompletion("session li", "list"))
    }

    @Test
    fun applyCompletionOnEmptyInputAppendsTrailingSpace() {
        assertEquals("help ", CLICompletionConsumer.applyCompletion("", "help"))
    }

    @Test
    fun applyCompletionKeepsEarlierTokens() {
        assertEquals(
            "set loop.detect minimal ",
            CLICompletionConsumer.applyCompletion("set loop.detect m", "minimal"),
        )
    }

    @Test
    fun nextTabIndexStartsAtZeroWhenNothingHighlighted() {
        assertEquals(0, CLICompletionConsumer.nextTabIndex(currentIndex = null, count = 3))
    }

    @Test
    fun nextTabIndexAdvances() {
        assertEquals(1, CLICompletionConsumer.nextTabIndex(currentIndex = 0, count = 3))
        assertEquals(2, CLICompletionConsumer.nextTabIndex(currentIndex = 1, count = 3))
    }

    @Test
    fun nextTabIndexWrapsAround() {
        assertEquals(0, CLICompletionConsumer.nextTabIndex(currentIndex = 2, count = 3))
    }
}
