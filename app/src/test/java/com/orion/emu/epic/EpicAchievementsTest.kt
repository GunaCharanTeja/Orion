package com.orion.emu.epic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EpicAchievementsTest {
    private val definitions = """{"data":{"Achievement":{"productAchievementsRecordBySandbox":{"achievements":[
        {"achievement":{"name":"a1","hidden":false,"unlockedDisplayName":"Won","lockedDisplayName":"???","unlockedDescription":"You won","lockedDescription":"","unlockedIconLink":"https://cdn.example/u.png","lockedIconLink":"http://insecure/l.png"}},
        {"achievement":{"name":"a2","hidden":true,"unlockedDisplayName":"Secret","lockedDisplayName":"","unlockedDescription":"","lockedDescription":"","unlockedIconLink":"","lockedIconLink":""}},
        {"achievement":{"name":""}}]}}}}"""
    private val progress = """{"data":{"PlayerAchievement":{"playerAchievementGameRecordsBySandbox":{"records":[{"playerAchievements":[
        {"playerAchievement":{"achievementName":"a1","unlocked":true,"unlockDate":"2024-05-01T12:00:00.000+0200"}},
        {"playerAchievement":{"achievementName":"a2","unlocked":false,"unlockDate":""}}]}]}}}}"""

    @Test fun definitionsAndUnlocksMerge() {
        val list = EpicAchievementsReply.merge(definitions, EpicAchievementsReply.unlocks(progress))
        assertEquals(2, list.size)
        assertTrue(list[0].unlocked)
        assertEquals("Won", list[0].name)
        assertEquals("You won", list[0].description)
        assertEquals(1714557600L, list[0].unlockedAt)
        assertEquals("https://cdn.example/u.png", list[0].iconUnlocked)
        // a picture over plain http is not used
        assertEquals("", list[0].iconLocked)
        assertFalse(list[1].unlocked)
        assertTrue(list[1].hidden)
        // a locked achievement with no locked name shows the unlocked one
        assertEquals("Secret", list[1].name)
    }

    @Test fun timesInEveryShapeEpicSends() {
        assertEquals(1714557600L, EpicAchievementsReply.time("2024-05-01T10:00:00.000Z"))
        assertEquals(1714557600L, EpicAchievementsReply.time("2024-05-01T12:00:00+02:00"))
        assertEquals(1714557600L, EpicAchievementsReply.time("2024-05-01T12:00:00.000+0200"))
        assertEquals(0L, EpicAchievementsReply.time("yesterday"))
        assertEquals(0L, EpicAchievementsReply.time(""))
    }

    @Test fun repliesThatAreNotWhatWeExpectGiveNothing() {
        assertTrue(EpicAchievementsReply.merge("""{"data":null}""", emptyMap()).isEmpty())
        assertTrue(EpicAchievementsReply.merge("<html>", emptyMap()).isEmpty())
        assertTrue(EpicAchievementsReply.unlocks("{}").isEmpty())
    }

    @Test fun keptListsComeBackAsTheyWereSaved() {
        val list = EpicAchievementsReply.merge(definitions, EpicAchievementsReply.unlocks(progress))
        val back = EpicAchievementsReply.fromJson(EpicAchievementsReply.toJson(list))
        assertNotNull(back)
        assertEquals(list.map { it.key to it.unlockedAt }, back!!.map { it.key to it.unlockedAt })
        assertEquals(list.map { it.name }, back.map { it.name })
        assertNull(EpicAchievementsReply.fromJson("not json"))
    }

    @Test fun requestsCarryTheirVariables() {
        val d = org.json.JSONObject(EpicAchievementsReply.definitionsBody("ns1", "en-US"))
        assertEquals("ns1", d.getJSONObject("variables").getString("sandboxId"))
        assertEquals("en-US", d.getJSONObject("variables").getString("locale"))
        val p = org.json.JSONObject(EpicAchievementsReply.progressBody("acc1", "ns1"))
        assertEquals("acc1", p.getJSONObject("variables").getString("epicAccountId"))
        assertTrue(p.getString("query").contains("playerAchievementGameRecordsBySandbox"))
    }
}
