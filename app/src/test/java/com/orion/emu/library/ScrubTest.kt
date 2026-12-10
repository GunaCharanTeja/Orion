package com.orion.emu.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ScrubTest {
    @Test
    fun `where the player keeps things is cut to a word`() {
        val text = "open /storage/emulated/0/Orion/Games/Half-Life failed; cache in /data/user/0/com.orion.emu/files/x; sd /storage/1A2B-3C4D/Games"
        val clean = Scrub.clean(text)
        assertFalse(clean.contains("emulated/0"))
        assertFalse(clean.contains("1A2B-3C4D"))
        assertFalse(clean.contains("com.orion.emu"))
        assertTrue(clean.contains("<storage>/Orion/Games/Half-Life"))
    }

    @Test
    fun `user names in wine and unix paths go`() {
        val clean = Scrub.clean("C:\\users\\Teja\\AppData\\Roaming and /home/teja/.wine and Z:/Users/bob/x")
        assertFalse(clean.contains("Teja"))
        assertFalse(clean.contains("teja"))
        assertFalse(clean.contains("bob"))
        assertTrue(clean.contains("\\users\\<user>\\AppData"))
    }

    @Test
    fun `addresses mails and ids go but loopback stays`() {
        val clean = Scrub.clean("peer 192.168.1.10:5555 and 10.0.0.2, me@example.com, steam 76561198000000001, mac aa:bb:cc:dd:ee:ff, 127.0.0.1")
        assertFalse(clean.contains("192.168"))
        assertFalse(clean.contains("10.0.0.2"))
        assertFalse(clean.contains("example.com"))
        assertFalse(clean.contains("76561198000000001"))
        assertFalse(clean.contains("aa:bb"))
        assertTrue(clean.contains("127.0.0.1"))
    }

    @Test
    fun `web addresses lose their query, their login and fragment but keep host and path`() {
        val clean = Scrub.clean("GET https://user:pw@cdn.example.com/depot/12345/chunk?token=abc123&x=1#frag failed")
        assertEquals("GET https://cdn.example.com/depot/12345/chunk?<removed> failed", clean)
    }

    @Test
    fun `tokens and keys go and hashes and paths stay`() {
        val key = "aB3dE5fG7hJ9kL1mN3pQ5rS7tU9vW1xY3zA5bC7dE9f"
        val hash = "0123456789abcdef0123456789abcdef01234567"
        val path = "/usr/lib/x86_64-linux-gnu/libvulkan_freedreno_extra"
        val jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcDEF123_-"
        val clean = Scrub.clean("key $key hash $hash path $path jwt $jwt")
        assertFalse(clean.contains(key))
        assertFalse(clean.contains("eyJhbGci"))
        assertTrue(clean.contains(hash))
        assertTrue(clean.contains(path))
    }

    @Test
    fun `words that announce a secret take their value with them`() {
        val clean = Scrub.clean("Authorization: Bearer abc.def.ghi\naccess_token=zzz999\nrefresh token QQQ")
        assertFalse(clean.contains("abc.def.ghi"))
        assertFalse(clean.contains("zzz999"))
        assertFalse(clean.contains("QQQ"))
    }

    @Test
    fun `strings the build was given never appear`() {
        val secret = "https://dl.example.org/s3cr3t-token-123/manifest"
        val clean = Scrub.clean("fetching $secret now and again dl.example.org/s3cr3t-token-123", listOf(secret, "s3cr3t-token-123"))
        assertFalse(clean.contains("s3cr3t"))
    }

    @Test
    fun `the same text gives the same result`() {
        val text = "a /storage/emulated/0/x 1.2.3.4 me@x.com"
        assertEquals(Scrub.clean(text), Scrub.clean(text))
    }
}
