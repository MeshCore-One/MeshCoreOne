package one.meshcore.remotenode

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RegionNameValidatorTest {
    @Test
    fun validateAcceptsAsciiAlphanumericHyphen() {
        assertNull(RegionNameValidator.validate("us-west-2", existingRegions = emptyList()))
        assertTrue(RegionNameValidator.isValid("Region1", existingRegions = emptyList()))
    }

    @Test
    fun aNonAsciiRegionNameIsInvalid() {
        val error = RegionNameValidator.validate("\u00CEle-de-France", emptyList())
        assertIs<RegionNameValidator.ValidationError.InvalidCharacters>(error)
    }

    @Test
    fun aPunctuationRegionNameIsInvalid() {
        val names = listOf("hello!", "foo@bar", "a&b", "test.region", "#Europe", "\$secret")
        for (name in names) {
            assertIs<RegionNameValidator.ValidationError.InvalidCharacters>(
                RegionNameValidator.validate(name, emptyList()),
                name,
            )
        }
    }

    @Test
    fun aRegionNameAtTheByteCapIsValid() {
        val name = "a".repeat(MAX_REGION_NAME_BYTES)
        assertEquals(MAX_REGION_NAME_BYTES, name.encodeToByteArray().size)
        assertTrue(RegionNameValidator.isValid(name, emptyList()))
    }

    @Test
    fun aDuplicateCheckKeepsTheNameCase() {
        assertTrue(RegionNameValidator.isValid("europe", listOf("Europe")))
    }

    @Test
    fun anEmptyRegionNameIsNotValid() {
        assertIs<RegionNameValidator.ValidationError.Empty>(
            RegionNameValidator.validate("", emptyList()),
        )
        assertFalse(RegionNameValidator.isValid("", emptyList()))
    }

    @Test
    fun validateRejectsEmptyInvalidLongDuplicate() {
        assertIs<RegionNameValidator.ValidationError.Empty>(RegionNameValidator.validate("  ", emptyList()))
        val invalid = RegionNameValidator.validate("bad name!", emptyList())
        assertIs<RegionNameValidator.ValidationError.InvalidCharacters>(invalid)
        val tooLong = RegionNameValidator.validate("a".repeat(31), emptyList())
        assertIs<RegionNameValidator.ValidationError.TooLong>(tooLong)
        assertEquals(30, tooLong.maxBytes)
        assertIs<RegionNameValidator.ValidationError.Duplicate>(RegionNameValidator.validate("us", listOf("us")))
        assertNull(RegionNameValidator.inlineError("  ", emptyList()))
        assertIs<RegionNameValidator.ValidationError.InvalidCharacters>(
            RegionNameValidator.inlineError("bad name!", emptyList()),
        )
        assertIs<RegionNameValidator.ValidationError.TooLong>(
            RegionNameValidator.inlineError("a".repeat(31), emptyList()),
        )
        assertIs<RegionNameValidator.ValidationError.Duplicate>(RegionNameValidator.inlineError("us", listOf("us")))
    }

    @Test
    fun privateRegionDetection() {
        assertTrue("\$secret".isPrivateRegion())
        assertFalse("public".isPrivateRegion())
    }

    @Test
    fun namedParentIsNilForUnscopedAndItsChildren() {
        val unscoped = RepeaterRegionEntry(
            name = "*",
            parentName = null,
            depth = 0,
            floodAllowed = true,
            isHome = false,
        )
        val on = RepeaterRegionEntry(
            name = "on",
            parentName = "*",
            depth = 1,
            floodAllowed = true,
            isHome = false,
        )
        assertNull(unscoped.namedParent)
        assertNull(on.namedParent)
        assertTrue(unscoped.isUnscoped)
    }

    @Test
    fun floodSpokenLabelCoversUnscopedAndChildParents() {
        val unscoped = RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false)
        val on = RepeaterRegionEntry("on", "*", 1, floodAllowed = true, isHome = false)
        val gta = RepeaterRegionEntry("gta", "on", 2, floodAllowed = true, isHome = false)
        val orphan = RepeaterRegionEntry("west", null, 0, floodAllowed = true, isHome = false)
        assertEquals(RegionFloodSpokenLabel.Unscoped, regionFloodSpokenLabel(unscoped))
        assertEquals(RegionFloodSpokenLabel.ChildOfUnscoped("on"), regionFloodSpokenLabel(on))
        assertEquals(RegionFloodSpokenLabel.ChildOfNamed("gta", "on"), regionFloodSpokenLabel(gta))
        assertEquals(RegionFloodSpokenLabel.NameOnly("west"), regionFloodSpokenLabel(orphan))
    }

    @Test
    fun namedParentIsTheImmediateNamedParent() {
        val gta = RepeaterRegionEntry(
            name = "gta",
            parentName = "on",
            depth = 2,
            floodAllowed = true,
            isHome = false,
        )
        val downtown = RepeaterRegionEntry(
            name = "downtown",
            parentName = "gta",
            depth = 3,
            floodAllowed = true,
            isHome = false,
        )
        assertEquals("on", gta.namedParent)
        assertEquals("gta", downtown.namedParent)
        assertFalse(
            RepeaterRegionEntry(
                name = "us",
                parentName = "*",
                depth = 1,
                floodAllowed = false,
                isHome = false,
            ).isWildcard,
        )
    }

    @Test
    fun aParentWithAChildCannotBeDeleted() {
        val regions = listOf(
            RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false),
            RepeaterRegionEntry("on", "*", 1, floodAllowed = true, isHome = false),
            RepeaterRegionEntry("gta", "on", 2, floodAllowed = true, isHome = false),
        )
        assertTrue(regionDeleteBlockedByChildren("on", regions))
        assertTrue(regionDeleteBlockedByChildren("*", regions))
        assertFalse(regionDeleteBlockedByChildren("gta", regions))
        assertFalse(regionDeleteBlockedByChildren("missing", regions))
    }

    @Test
    fun addChildOnUnscopedUsesUnscopedParent() {
        val star = RepeaterRegionEntry("*", null, 0, floodAllowed = true, isHome = false)
        val on = RepeaterRegionEntry("on", "*", 1, floodAllowed = true, isHome = false)
        assertEquals(RepeaterRegionEntry.Parent.Unscoped, addChildParentFor(star))
        assertEquals(RepeaterRegionEntry.Parent.Named("on"), addChildParentFor(on))
    }

    @Test
    fun parentPickerShowsWildcardDisplayForUnscoped() {
        assertTrue(parentPickerShowsWildcardDisplay(RepeaterRegionEntry.Parent.Unscoped))
        assertTrue(parentPickerShowsWildcardDisplay(RepeaterRegionEntry.Parent.Named(WILDCARD_REGION_NAME)))
        assertFalse(parentPickerShowsWildcardDisplay(RepeaterRegionEntry.Parent.Named("on")))
        assertNull(parentPickerNamedLabel(RepeaterRegionEntry.Parent.Unscoped))
        assertNull(parentPickerNamedLabel(RepeaterRegionEntry.Parent.Named(WILDCARD_REGION_NAME)))
        assertEquals("on", parentPickerNamedLabel(RepeaterRegionEntry.Parent.Named("on")))
    }

    @Test
    fun regionMutationsStayOffWhileUnloadedLoadingOrSaving() {
        assertTrue(regionMutationsAllowed(regionsLoaded = true, isLoadingRegions = false, isSavingRegions = false))
        assertFalse(regionMutationsAllowed(regionsLoaded = false, isLoadingRegions = false, isSavingRegions = false))
        assertFalse(regionMutationsAllowed(regionsLoaded = true, isLoadingRegions = true, isSavingRegions = false))
        assertFalse(regionMutationsAllowed(regionsLoaded = true, isLoadingRegions = false, isSavingRegions = true))
    }
}
