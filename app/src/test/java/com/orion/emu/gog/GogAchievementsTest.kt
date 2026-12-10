package com.orion.emu.gog

import com.orion.emu.library.StoreAchievement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GogAchievementsTest {
    private val reply = """{"total_count":3,"items":[
        {"achievement_id":"1","achievement_key":"FIRST","visible":true,"name":" First blood ","description":"Win once","image_url_unlocked":"https://images.gog-statics.com/a.png","image_url_locked":"https://images.gog-statics.com/b.png","rarity":9.5,"rarity_level_description":"Rare","date_unlocked":"2026-04-02T20:34:00+00:00"},
        {"achievement_id":"2","achievement_key":"SECRET","visible":false,"name":"???","description":"","image_url_unlocked":"http://evil.example/x.png","image_url_locked":"","date_unlocked":null},
        {"name":"no key"}],"next_page_token":"abc"}"""

    @Test fun readsTheItemsAndTheNextPage() {
        val (list, next) = GogAchievementsReply.parse(reply)
        assertEquals(listOf("FIRST", "SECRET"), list.map { it.key })
        assertEquals("First blood", list[0].name)
        assertTrue(list[0].unlocked)
        assertEquals(1775162040L, list[0].unlockedAt)
        assertEquals("Rare", list[0].rarity)
        assertFalse(list[1].unlocked)
        assertTrue(list[1].hidden)
        assertEquals("abc", next)
    }

    @Test fun picturesOnlyFromGogOverHttps() {
        val (list, _) = GogAchievementsReply.parse(reply)
        assertEquals("https://images.gog-statics.com/a.png", list[0].iconUnlocked)
        assertEquals("", list[1].iconUnlocked)
        assertEquals("", GogAchievementsReply.picture("https://gog.com.evil.example/x.png"))
        assertEquals("https://items.gog.com/x.png", GogAchievementsReply.picture("https://items.gog.com/x.png"))
    }

    @Test fun aReplyThatIsNotJsonIsNoAchievements() {
        assertEquals(emptyList<StoreAchievement>(), GogAchievementsReply.parse("<html>").first)
        assertNull(GogAchievementsReply.parse("""{"items":[]}""").second)
    }

    @Test fun theAddressNamesTheClientAndTheUser() {
        assertEquals("https://gameplay.gog.com/clients/111/users/222/achievements", GogAchievementsReply.url("111", "222"))
        assertTrue(GogAchievementsReply.url("111", "222", "a b").endsWith("?page_token=a+b"))
    }
}
