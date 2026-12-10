package com.orion.emu.library

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestTest {
    private val sha = "a".repeat(64)

    private fun pair(): KeyPair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()

    private val main = pair()
    private val keys = Manifests.keys(mapOf("k1" to Base64.getEncoder().encodeToString(main.public.encoded)))

    private fun body(serial: Long = 5, expires: Long = 0, edit: JSONObject.() -> Unit = {}): String = JSONObject("""
        {"level":1,"serial":$serial,"channel":"stable","issued":1000,"expires":$expires,
         "app":{"code":22,"name":"1.1.0","size":70000000,"sha256":"$sha","urls":["https://dl.example/orion-1.1.0.apk"],
                "changes":"Faster start","needsBase":3,"rollout":25},
         "base":{"level":3,"packs":[
            {"id":"rootfs","version":22,"size":228000000,"sha256":"$sha","unpacked":869000000,"urls":["https://dl.example/rootfs.tzst","https://mirror.example/rootfs.tzst"]},
            {"id":"fexcore","version":2610,"size":1200000,"sha256":"$sha","optional":true,"urls":["https://dl.example/fex.tzst"]}]},
         "parts":[{"type":"DXVK","name":"dxvk-2.3.1","code":4,"size":3900000,"sha256":"$sha","standard":true,"changes":"fix","urls":["https://dl.example/dxvk.wcp"]}]}
    """).apply(edit).toString()

    private fun envelope(text: String, key: KeyPair = main, name: String = "k1"): ByteArray {
        val payload = text.toByteArray()
        val signature = Signature.getInstance("SHA256withECDSA").apply { initSign(key.private); update(payload) }.sign()
        return JSONObject()
            .put("key", name)
            .put("signature", Base64.getEncoder().encodeToString(signature))
            .put("payload", Base64.getEncoder().encodeToString(payload))
            .toString().toByteArray()
    }

    private fun fails(message: String, run: () -> Unit) {
        try {
            run()
            throw AssertionError("should have failed: $message")
        } catch (e: ManifestException) {
            assertTrue("'${e.message}' should mention '$message'", e.message!!.contains(message))
        }
    }

    @Test fun readsASignedManifest() {
        val manifest = Manifests.open(envelope(body()), keys, last = 0, now = 2000)
        assertEquals(5, manifest.serial)
        assertEquals("stable", manifest.channel)
        assertEquals(22, manifest.release!!.code)
        assertEquals(3, manifest.baseLevel)
        assertEquals(listOf("rootfs", "fexcore"), manifest.packs.map { it.id })
        assertEquals(2, manifest.packs[0].asset.urls.size)
        assertEquals(869_000_000L, manifest.packs[0].asset.unpacked)
        assertTrue(manifest.packs[1].optional)
        assertEquals("dxvk-2.3.1", manifest.parts.single().name)
        assertTrue(manifest.parts.single().standard)
    }

    @Test fun aChangedManifestIsNotTrusted() {
        val good = JSONObject(String(envelope(body())))
        val changed = body { getJSONObject("app").put("code", 99) }
        good.put("payload", Base64.getEncoder().encodeToString(changed.toByteArray()))
        fails("not signed properly") { Manifests.open(good.toString().toByteArray(), keys, 0, 0) }
    }

    @Test fun aManifestSignedByAnotherKeyIsNotTrusted() {
        fails("not signed properly") { Manifests.open(envelope(body(), key = pair()), keys, 0, 0) }
    }

    @Test fun aKeyThatIsNotKnownIsNotTrusted() {
        fails("does not know") { Manifests.open(envelope(body(), name = "k9"), keys, 0, 0) }
    }

    @Test fun aSecondKeyCanTakeOver() {
        val next = pair()
        val both = Manifests.keys(mapOf(
            "k1" to Base64.getEncoder().encodeToString(main.public.encoded),
            "k2" to Base64.getEncoder().encodeToString(next.public.encoded),
        ))
        Manifests.open(envelope(body(), key = next, name = "k2"), both, 0, 0)
        Manifests.open(envelope(body()), both, 0, 0)
    }

    @Test fun anOlderManifestThanOneSeenIsNotUsed() {
        fails("older") { Manifests.open(envelope(body(serial = 4)), keys, last = 5, now = 0) }
        Manifests.open(envelope(body(serial = 5)), keys, last = 5, now = 0)
    }

    @Test fun anOutOfDateManifestIsNotUsed() {
        fails("out of date") { Manifests.open(envelope(body(expires = 1500)), keys, 0, now = 2000) }
        Manifests.open(envelope(body(expires = 3000)), keys, 0, now = 2000)
    }

    @Test fun anAddressThatIsNotSecureIsRefused() {
        val http = body { getJSONObject("app").put("urls", org.json.JSONArray(listOf("http://dl.example/x.apk"))) }
        fails("not in a form") { Manifests.open(envelope(http), keys, 0, 0) }
    }

    @Test fun aFileWithoutAProperHashIsRefused() {
        val short = body { getJSONObject("app").put("sha256", "abc") }
        fails("not in a form") { Manifests.open(envelope(short), keys, 0, 0) }
    }

    @Test fun aFileWithoutASizeIsRefused() {
        val none = body { getJSONObject("app").put("size", 0) }
        fails("not in a form") { Manifests.open(envelope(none), keys, 0, 0) }
    }

    @Test fun aNewerFormatIsNotGuessedAt() {
        fails("not in a form") { Manifests.open(envelope(body { put("level", 2) }), keys, 0, 0) }
    }

    @Test fun nonsenseIsNotTrusted() {
        fails("could not be read") { Manifests.open("not json".toByteArray(), keys, 0, 0) }
        fails("could not be read") { Manifests.open("{}".toByteArray(), keys, 0, 0) }
        fails("could not be read") { Manifests.open(JSONObject().put("key", "k1").put("signature", "!!").put("payload", "!!").toString().toByteArray(), keys, 0, 0) }
    }

    @Test fun acceptsWhatTheSigningToolMakes() {
        // signed by tools/manifest/orion_manifest.py with OpenSSL, with a key that was thrown away
        val loader = javaClass.classLoader!!
        val envelope = loader.getResourceAsStream("signed-by-openssl.json")!!.readBytes()
        val key = loader.getResourceAsStream("signed-by-openssl.pub")!!.readBytes().toString(Charsets.UTF_8).trim()
        val manifest = Manifests.open(envelope, Manifests.keys(mapOf("interop" to key)), last = 0, now = 0)
        assertEquals(7, manifest.serial)
        assertEquals(22, manifest.release!!.code)
        // and not with another key
        fails("not signed properly") { Manifests.open(envelope, keys.mapKeys { "interop" }, 0, 0) }
    }

    @Test fun aManifestWithoutAReleaseHasNone() {
        val none = body { remove("app") }
        assertNull(Manifests.open(envelope(none), keys, 0, 0).release)
    }

    @Test fun rolloutDecidesWhoGetsARelease() {
        val m = Manifests.open(envelope(body()), keys, 0, 0)
        val r = m.release!!
        assertEquals(25, r.rollout)
        assertTrue(m.offered(r.rollout, r.withdrawn, bucket = 24))
        assertFalse(m.offered(r.rollout, r.withdrawn, bucket = 25))
        assertFalse(m.offered(100, withdrawn = true, bucket = 0))
    }
}
