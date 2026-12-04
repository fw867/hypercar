package io.github.hypercar.carui

import java.util.Locale
import org.junit.Assert.*
import org.junit.Test

class ExternalActionLanguageTest {
    @Test fun customFavoriteRequiresOneActionMatchingTheCurrentState() {
        for (actions in listOf(listOf("收藏", "Remove from favorites"), listOf("Remove from favorites", "收藏"))) {
            assertEquals("Remove from favorites", FavoriteActionLabels.select(actions, true) { it })
            assertEquals("收藏", FavoriteActionLabels.select(actions, false) { it })
            assertNull(FavoriteActionLabels.select(actions, null) { it })
        }
        assertNull(FavoriteActionLabels.select(listOf("收藏", "Like"), false) { it })
        assertNull(FavoriteActionLabels.select(listOf("收藏"), true) { it })
        assertEquals("取消收藏", FavoriteActionLabels.select(listOf("取消收藏"), null) { it })
    }
    @Test fun favoriteActionsAcceptBothEnglishSpellingsAndChinese() {
        for (label in listOf("收藏", " Add to Favourites ", "add to favorites")) {
            assertTrue(label, FavoriteActionLabels.supported(label))
            assertFalse(label, FavoriteActionLabels.liked(label))
        }
        for (label in listOf("取消收藏", "Remove from favourites", "remove from favorites")) {
            assertTrue(label, FavoriteActionLabels.supported(label))
            assertTrue(label, FavoriteActionLabels.liked(label))
        }
        assertFalse(FavoriteActionLabels.supported("Play favourites"))
    }

    @Test fun speechLanguageFollowsTheApplicationAndPreservesRegionalChoices() {
        assertEquals("en", speechRecognitionLanguage(Locale.ENGLISH))
        assertEquals("en-GB", speechRecognitionLanguage(Locale.UK))
        assertEquals("zh-CN", speechRecognitionLanguage(Locale.forLanguageTag("zh-Hans")))
        assertEquals("zh-HK", speechRecognitionLanguage(Locale.forLanguageTag("zh-HK")))
    }
}
