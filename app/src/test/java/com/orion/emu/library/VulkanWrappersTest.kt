package com.orion.emu.library

import com.orion.emu.core.EnvVars
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VulkanWrappersTest {
    private fun base() = EnvVars().apply {
        put("WRAPPER_DEVICE_NAME", "Some card"); put("WRAPPER_VENDOR_ID", "4318"); put("WRAPPER_VMEM_MAX_SIZE", "2048")
        put("WRAPPER_RESOURCE_TYPE", "auto"); put("WRAPPER_DISABLE_PRESENT_WAIT", "1"); put("WRAPPER_VK_VERSION", "1.3.289")
    }

    @Test
    fun theChoiceIsOrionsUnlessTheConfigNamesAnotherAndDxmlIsNotRunning() {
        assertEquals("orion", VulkanWrappers.of(emptyMap(), false).id)
        assertEquals("orion", VulkanWrappers.of(mapOf("wrapper" to "gone"), false).id)
        assertEquals("fristonerr", VulkanWrappers.of(mapOf("wrapper" to "fristonerr"), false).id)
        assertEquals("orion", VulkanWrappers.of(mapOf("wrapper" to "fristonerr"), true).id)
    }

    @Test
    fun theDefaultOfEverySettingSetsNothing() {
        for (wrapper in VulkanWrappers.all) {
            val env = EnvVars()
            VulkanWrappers.adapt(wrapper, mapOf("wrapper" to wrapper.id), env, "auto", false)
            val set = env.toString().trim()
            // the only thing a wrapper sets by itself is what it was told about the textures
            assertTrue("${wrapper.id}: $set", wrapper.id == "gamenative" || wrapper.id == "fristonerr" || set.isEmpty())
        }
    }

    @Test
    fun aChosenValueSetsItsVariables() {
        val env = EnvVars()
        VulkanWrappers.adapt(VulkanWrappers.FRISTONERR, mapOf("depth" to "safe", "clip" to "off", "oneByOne" to "1"), env, "partial", false)
        assertEquals("safe", env.get("WRAPPER_REDUCE_DEPTH_FORMAT"))
        assertEquals("1", env.get("DISABLE_CLIP_DISTANCE"))
        assertEquals("1", env.get("WRAPPER_ONE_BY_ONE"))
        assertFalse(env.has("FORCE_CLIP_DISTANCE"))
        val gn = EnvVars()
        VulkanWrappers.adapt(VulkanWrappers.GAMENATIVE, mapOf("quality" to "high"), gn, "auto", false)
        assertEquals("4x4", gn.get("WRAPPER_ASTC_BLOCK"))
    }

    @Test
    fun aWrapperLosesWhatItWouldNotUnderstand() {
        val leegao = base()
        VulkanWrappers.adapt(VulkanWrappers.LEEGAO, emptyMap(), leegao, "auto", false)
        for (name in listOf("WRAPPER_DEVICE_NAME", "WRAPPER_VENDOR_ID", "WRAPPER_VMEM_MAX_SIZE", "WRAPPER_RESOURCE_TYPE", "WRAPPER_DISABLE_PRESENT_WAIT")) assertFalse(name, leegao.has(name))
        assertEquals("1.3.289", leegao.get("MESA_VK_VERSION_OVERRIDE"))

        val frist = base()
        VulkanWrappers.adapt(VulkanWrappers.FRISTONERR, mapOf("disablePresentWait" to "1"), frist, "auto", true)
        assertEquals("Some card", frist.get("WRAPPER_DEVICE_NAME"))
        assertFalse(frist.has("WRAPPER_RESOURCE_TYPE"))
        assertEquals("1", frist.get("NO_PRESENT_WAIT"))
        assertEquals("1", frist.get("NO_BCN_EMULATION"))

        val own = base()
        VulkanWrappers.adapt(VulkanWrappers.ORION_WRAPPER, emptyMap(), own, "auto", true)
        assertEquals("auto", own.get("WRAPPER_RESOURCE_TYPE"))
        assertEquals("1", own.get("WRAPPER_DISABLE_PRESENT_WAIT"))
    }

    @Test
    fun everyDownloadIsPinnedAndOrionsOwnIsNot() {
        assertEquals(null, VulkanWrappers.ORION_WRAPPER.pack)
        val packs = VulkanWrappers.all.mapNotNull { it.pack }
        assertEquals(packs.size, packs.toSet().size)
        for (wrapper in VulkanWrappers.all.filter { it.pack != null }) {
            val asset = wrapper.asset!!
            assertTrue(wrapper.id, asset.urls.all { it.startsWith("https://") })
            assertEquals(64, asset.sha256.length)
            assertTrue(asset.size > 0)
            assertNotNull(VulkanWrappers.pack(wrapper.pack!!))
        }
        assertEquals(null, VulkanWrappers.pack("graphics_driver/wrapper.tzst"))
    }

    @Test
    fun theWrapperInTheSystemIsOrionsUntilAnotherIsPutOverIt() {
        val root = File.createTempFile("root", "").apply { delete(); mkdirs() }
        try {
            assertEquals("orion", VulkanWrappers.current(root))
            File(root, ".orion").mkdirs()
            File(root, ".orion/applied-wrapper").writeText("leegao")
            assertEquals("leegao", VulkanWrappers.current(root))
            VulkanWrappers.forget(root)
            assertEquals("orion", VulkanWrappers.current(root))
        } finally {
            root.deleteRecursively()
        }
    }
}

class DxmlWrapperRuleTest {
    @Test
    fun dxmlForcesOrionsWrapperTheSystemDriverAndPassthrough() {
        val config = com.orion.emu.core.GraphicsDriverConfig.parseGraphicsDriverConfig(
            com.orion.emu.core.DXMLPolicy.apply("dxml", "wrapper=fristonerr;version=Turnip;passthrough=0;vulkanVersion=1.3"),
        )
        assertEquals("orion", config["wrapper"])
        assertEquals("System", config["version"])
        assertEquals("1", config["passthrough"])
        val other = com.orion.emu.core.GraphicsDriverConfig.parseGraphicsDriverConfig(
            com.orion.emu.core.DXMLPolicy.apply("dxvk+vkd3d", "wrapper=fristonerr;passthrough=1"),
        )
        assertEquals("fristonerr", other["wrapper"])
        assertEquals("0", other["passthrough"])
    }
}

class WrapperExtrasTest {
    @Test
    fun everyExtraSetsNothingByDefaultAndKeysAreUnique() {
        for (wrapper in VulkanWrappers.all) {
            assertEquals(wrapper.id, wrapper.extras.map { it.key }.distinct().size, wrapper.extras.size)
            for (extra in wrapper.extras) assertTrue("${wrapper.id}/${extra.key}", extra.values.first().env.isEmpty())
        }
    }

    @Test
    fun ordersAndGameNativeShareTheShaderSwitchesAndLeegaoHasNone() {
        val orion = VulkanWrappers.ORION_WRAPPER.extras.map { it.key }
        val gamenative = VulkanWrappers.GAMENATIVE.extras.map { it.key }
        assertTrue("shaderConstants" in orion && "shaderConstants" in gamenative)
        assertTrue("foldVertex" in orion && "foldVertex" !in gamenative)
        assertTrue(VulkanWrappers.LEEGAO.extras.none { it.key == "shaderConstants" })
    }
}
