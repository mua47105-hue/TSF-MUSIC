package com.tsf.music

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import org.w3c.dom.NodeList

class ManifestWindowPolicyTest {
    private val rawXml: String by lazy {
        manifestFile().readText()
    }
    private fun parse(file: File): Element {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        return factory.newDocumentBuilder().parse(file).documentElement
    }
    private val root: Element by lazy { parse(manifestFile()) }
    private val application: Element by lazy {
        root.getElementsByTagName("application").item(0) as Element
    }

    private fun manifestFile(): File {
        val base = System.getProperty("tsf.app.dir")?.let(::File) ?: File(".")
        val candidates = listOf(
            File(base, "src/main/AndroidManifest.xml"),
            File(base, "app/src/main/AndroidManifest.xml"),
            File("src/main/AndroidManifest.xml"),
            File("native/app/src/main/AndroidManifest.xml"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error("AndroidManifest.xml not found; tried ${candidates.map { it.absolutePath }}")
    }

    private fun Element.attr(name: String): String? {
        val attrs = attributes ?: return null
        for (i in 0 until attrs.length) {
            val a = attrs.item(i)
            if (a.localName == name || a.nodeName == "android:$name" || a.nodeName == name) {
                return a.nodeValue
            }
        }
        return null
    }

    private fun Element.children(tag: String): List<Element> {
        val out = mutableListOf<Element>()
        collect(this, tag, out)
        return out
    }

    private fun collect(node: Element, tag: String, out: MutableList<Element>) {
        val children = node.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child is Element) {
                if (child.tagName == tag) out += child
                collect(child, tag, out)
            }
        }
    }

    @DisplayName("F31: resizeableActivity is explicitly true; max aspect 2.6 + legacy meta 2.6")
    @Test
    fun resizeableAndAspect() {
        assertEquals("true", application.attr("resizeableActivity"))
        assertEquals("2.6", application.attr("maxAspectRatio"))
        assertNull(application.attr("minAspectRatio"))
        assertFalse(rawXml.contains("minAspectRatio"))

        val metas = application.children("meta-data")
        val maxAspect = metas.filter { it.attr("name") == "android.max_aspect" }
        assertEquals(1, maxAspect.size)
        // Parse the ACTUAL manifest value (not a literal-vs-literal tautology).
        assertEquals(2.6, maxAspect.single().attr("value")!!.toDouble())
    }

    @DisplayName("F31: all four compat-framework properties present exactly once, value false")
    @Test
    fun compatOptOuts() {
        val expected = listOf(
            "android.window.PROPERTY_COMPAT_ALLOW_USER_ASPECT_RATIO_OVERRIDE",
            "android.window.PROPERTY_COMPAT_ALLOW_MIN_ASPECT_RATIO_OVERRIDE",
            "android.window.PROPERTY_COMPAT_ALLOW_ORIENTATION_OVERRIDE",
            "android.window.PROPERTY_COMPAT_ALLOW_RESIZEABLE_ACTIVITY_OVERRIDES",
        )
        val properties = application.children("property")
        assertEquals(4, properties.size)
        assertEquals(expected.sorted(), properties.mapNotNull { it.attr("name") }.sorted())
        for (p in properties) {
            assertEquals("false", p.attr("value"), "property ${p.attr("name")} must be false")
        }
        // Upserted idempotently: no duplicate property names.
        assertEquals(4, properties.mapNotNull { it.attr("name") }.toSet().size)
    }

    @DisplayName("F31: no activity carries a screenOrientation lock; MainActivity exported launcher")
    @Test
    fun orientationFreeActivities() {
        val activities = application.children("activity")
        assertTrue(activities.isNotEmpty())
        for (a in activities) {
            assertNull(a.attr("screenOrientation"), "activity ${a.attr("name")} must not lock orientation")
            assertEquals(null, a.attr("minAspectRatio"))
        }
        assertFalse(rawXml.contains("screenOrientation"))

        val main = activities.firstOrNull { it.attr("name") == ".MainActivity" }
        assertNotNull(main)
        assertEquals("true", main!!.attr("exported"))
        val actions = main.children("action").mapNotNull { it.attr("name") }
        val categories = main.children("category").mapNotNull { it.attr("name") }
        assertTrue(actions.contains("android.intent.action.MAIN"))
        assertTrue(categories.contains("android.intent.category.LAUNCHER"))
    }

    @DisplayName("F31: supports-screens declares all screen classes + anyDensity true")
    @Test
    fun supportsScreens() {
        val supports = root.getElementsByTagName("supports-screens")
        assertEquals(1, supports.length)
        val element = supports.item(0) as Element
        assertEquals("true", element.attr("largeScreens"))
        assertEquals("true", element.attr("xlargeScreens"))
        assertEquals("true", element.attr("normalScreens"))
        assertEquals("true", element.attr("smallScreens"))
        assertEquals("true", element.attr("anyDensity"))
    }

    @DisplayName("F31: shell manifest carries core service permissions for later audio waves")
    @Test
    fun shellPermissions() {
        val permissions = (0 until root.getElementsByTagName("uses-permission").length)
            .map { (root.getElementsByTagName("uses-permission").item(it) as Element).attr("name") }
            .toSet()
        val expected = setOf(
            "android.permission.INTERNET",
            // A47/F3: read the active transport + observe connectivity changes.
            "android.permission.ACCESS_NETWORK_STATE",
            // #41: Focus Mode phase-end haptic pulse (D36).
            "android.permission.VIBRATE",
            "android.permission.WAKE_LOCK",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK",
            "android.permission.POST_NOTIFICATIONS",
        )
        assertEquals(expected, permissions)
    }

    @DisplayName("F31: merged manifest keeps window policy / source fields after AGP merge")
    @Test
    fun mergedManifestLock() {
        val base = System.getProperty("tsf.app.dir")?.let(::File) ?: File(".")
        val merged = File(base, "build/intermediates/merged_manifest/debug/processDebugMainManifest/AndroidManifest.xml")
        assertTrue(merged.isFile, "missing merged manifest at ${merged.absolutePath}")
        val mergedRoot = parse(merged)
        assertEquals("com.tsf.music", mergedRoot.attr("package"))
        assertNull(mergedRoot.attr("minAspectRatio"))
        val mergedApp = mergedRoot.getElementsByTagName("application").item(0) as Element
        assertEquals("true", mergedApp.attr("resizeableActivity"))
        assertEquals("2.6", mergedApp.attr("maxAspectRatio"))
        assertNull(mergedApp.attr("minAspectRatio"))
        val maxAspectMeta = mergedApp.children("meta-data")
            .filter { it.attr("name") == "android.max_aspect" }
        assertEquals(1, maxAspectMeta.size)
        assertEquals("2.6", maxAspectMeta.single().attr("value"))
        val expectedProps = listOf(
            "android.window.PROPERTY_COMPAT_ALLOW_USER_ASPECT_RATIO_OVERRIDE",
            "android.window.PROPERTY_COMPAT_ALLOW_MIN_ASPECT_RATIO_OVERRIDE",
            "android.window.PROPERTY_COMPAT_ALLOW_ORIENTATION_OVERRIDE",
            "android.window.PROPERTY_COMPAT_ALLOW_RESIZEABLE_ACTIVITY_OVERRIDES",
        )
        val mergedProps = mergedApp.children("property")
        assertEquals(expectedProps.sorted(), mergedProps.mapNotNull { it.attr("name") }.sorted())
        for (p in mergedProps) assertEquals("false", p.attr("value"))
        val mergedActivities = mergedApp.children("activity")
        assertTrue(mergedActivities.any { it.attr("name") == "com.tsf.music.MainActivity" })
        for (a in mergedActivities) {
            assertNull(a.attr("screenOrientation"), "merged activity ${a.attr("name")} must not lock orientation")
        }
        val mergedScreens = mergedRoot.getElementsByTagName("supports-screens")
        assertEquals(1, mergedScreens.length)
        val screens = mergedScreens.item(0) as Element
        for (flag in listOf("anyDensity", "largeScreens", "normalScreens", "smallScreens", "xlargeScreens")) {
            assertEquals("true", screens.attr(flag), "merged supports-screens $flag")
        }
        assertEquals("24", mergedRoot.getElementsByTagName("uses-sdk").item(0).let { (it as Element).attr("minSdkVersion") })
        assertEquals("36", (mergedRoot.getElementsByTagName("uses-sdk").item(0) as Element).attr("targetSdkVersion"))
    }
}
