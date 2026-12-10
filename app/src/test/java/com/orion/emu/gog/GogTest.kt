package com.orion.emu.gog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GogTest {
    @Test fun codeIsReadOnlyFromGogsOwnRedirect() {
        assertEquals("abcdef12345", GogAuth.codeFrom("https://embed.gog.com/on_login_success?origin=client&code=abcdef12345"))
        assertNull(GogAuth.codeFrom("http://embed.gog.com/on_login_success?code=abcdef12345"))
        assertNull(GogAuth.codeFrom("https://embed.gog.com.evil.net/on_login_success?code=abcdef12345"))
        assertNull(GogAuth.codeFrom("https://user@embed.gog.com/on_login_success?code=abcdef12345"))
        assertNull(GogAuth.codeFrom("https://embed.gog.com/other?code=abcdef12345"))
        assertNull(GogAuth.codeFrom("https://embed.gog.com/on_login_success?code=abc"))
        assertNull(GogAuth.codeFrom("https://embed.gog.com/on_login_success?code=abcdef12345&code=abcdef67890"))
        assertNull(GogAuth.codeFrom("https://embed.gog.com/on_login_success?code=abc%20def12345"))
        assertNull(GogAuth.codeFrom("not an address"))
    }

    @Test fun loginAddressEncodesTheRedirect() {
        assertTrue(GogAuth.loginUrl.contains("redirect_uri=https%3A%2F%2Fembed.gog.com%2Fon_login_success%3Forigin%3Dclient"))
        assertTrue(GogAuth.loginUrl.startsWith("https://auth.gog.com/auth?"))
    }

    @Test fun tokensComeFromTheReplyAndRefreshKeepsWhatItLacks() {
        val first = GogAuth.tokens("""{"access_token":"A","refresh_token":"R","user_id":"123","expires_in":3600}""", 1000)!!
        assertEquals("A", first.access)
        assertEquals(1000 + 3_600_000L, first.expires)
        val named = first.withName("someone")
        val again = GogAuth.tokens("""{"access_token":"B","expires_in":60}""", 5000, named)!!
        assertEquals("B", again.access)
        assertEquals("R", again.refresh)
        assertEquals("123", again.userId)
        assertEquals("someone", again.userName)
        assertNull(GogAuth.tokens("""{"access_token":"B"}""", 0))
        assertNull(GogAuth.tokens("""{"access_token":"B","refresh_token":"R","user_id":"12x"}""", 0))
        assertNull(GogAuth.tokens("nope", 0))
    }

    @Test fun refreshIsDueFiveMinutesBeforeTheEnd() {
        val t = GogAuth.Tokens("a", "r", 1_000_000, "1", null)
        assertFalse(t.needsRefresh(600_000))
        assertTrue(t.needsRefresh(700_000))
    }

    @Test fun tokensSurviveSealing() {
        val t = GogAuth.Tokens("a", "r", 42, "7", "name")
        val back = GogAuth.Tokens.fromJson(t.toJson())!!
        assertEquals("a", back.access); assertEquals("r", back.refresh); assertEquals(42L, back.expires); assertEquals("7", back.userId); assertEquals("name", back.userName)
        assertNull(GogAuth.Tokens.fromJson(GogAuth.Tokens("a", "r", 1, "7", null).toJson())!!.userName)
        assertFalse(t.toString().contains("a\"")) // never prints the token
    }

    @Test fun onlyGogHostsAreFollowed() {
        assertTrue(GogAuth.trusted("https://images-1.gog-statics.com/abc_800.jpg"))
        assertTrue(GogAuth.trusted("https://cdn.gog.com/x"))
        assertFalse(GogAuth.trusted("http://cdn.gog.com/x"))
        assertFalse(GogAuth.trusted("https://evilgog.com/x"))
        assertFalse(GogAuth.trusted("https://cdn.gog.com.evil.net/x"))
        assertFalse(GogAuth.trusted(null))
    }

    @Test fun ownedListKeepsWindowsGamesOnly() {
        val page = """{"totalPages":3,"products":[
            {"id":1207658930,"title":" Game One ","image":"//images-1.gog-statics.com/abc123","worksOn":{"Windows":true,"Mac":false}},
            {"id":2,"title":"Mac only","image":"//images-1.gog-statics.com/zzz","worksOn":{"Windows":false}},
            {"id":"x3","title":"Bad id","worksOn":{"Windows":true}},
            {"id":4,"title":"","worksOn":{"Windows":true}},
            {"id":5,"title":"Evil picture","image":"//evil.example.com/pic","worksOn":{"Windows":true}}]}"""
        val (products, pages) = GogCatalog.parsePage(page)!!
        assertEquals(3, pages)
        assertEquals(listOf("1207658930", "5"), products.map { it.id })
        assertEquals("Game One", products[0].title)
        assertEquals("//images-1.gog-statics.com/abc123", products[0].image)
        assertNull(products[1].image)
        assertNull(GogCatalog.parsePage("{}"))
        assertNull(GogCatalog.parsePage("garbage"))
    }

    @Test fun gamesDbGivesCoverAndBackdrop() {
        val (cover, background) = GogCatalog.parseGamesDb(
            """{"game":{"vertical_cover":{"url_format":"https://images.gog-statics.com/v{formatter}.{ext}"},
                "background":{"url_format":"https://images.gog-statics.com/b{formatter}.{ext}"}}}""",
        )
        assertEquals("https://images.gog-statics.com/v.jpg", cover)
        assertEquals("https://images.gog-statics.com/b.jpg", background)
        val (c2, b2) = GogCatalog.parseGamesDb("""{"game":{"cover":{"url_format":"https://evil.example/c.{ext}"}}}""")
        assertNull(c2); assertNull(b2)
        val p = GogProduct("1", "G", "//images-1.gog-statics.com/h", cover, background)
        assertEquals(listOf("https://images.gog-statics.com/v.jpg", "https://images-1.gog-statics.com/h_800.jpg"), GogCatalog.coverUrls(p))
        assertNotNull(GogCatalog.heroUrls(p).firstOrNull())
    }

    @Test fun zlibRepliesAreUnpackedAndPlainOnesLeftAlone() {
        val packed = java.io.ByteArrayOutputStream().also { o -> java.util.zip.DeflaterOutputStream(o).use { it.write("{\"a\":1}".toByteArray()) } }.toByteArray()
        assertEquals("{\"a\":1}", String(GogSession.unzlib(packed, 1000)))
        assertEquals("{\"a\":1}", String(GogSession.unzlib("{\"a\":1}".toByteArray(), 1000)))
    }
}
