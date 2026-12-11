package no.nordicsemi.android.mcumgr.dfu

import no.nordicsemi.android.mcumgr.dfu.mcuboot.model.TargetImage
import no.nordicsemi.android.mcumgr.exception.McuMgrException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class ZipPackageTest {

    private val image: ByteArray = resource("slinky-no-prot-tlv.img")
    private val otherImage: ByteArray = resource("slinky-prot-tlv.img")

    @Test
    fun `images are matched with the manifest, a missing slot defaults to secondary`() {
        // The format created by the nRF Connect SDK: the index is a string, there is no slot.
        val zip = zip(
            "manifest.json" to """
                {
                    "format-version": 1,
                    "files": [
                        {
                            "type": "application",
                            "image_index": "0",
                            "slot_index_primary": "1",
                            "slot_index_secondary": "2",
                            "file": "app.signed.bin"
                        }
                    ]
                }
            """.trimIndent().toByteArray(),
            "app.signed.bin" to image,
        )

        val images = ZipPackage(zip).getBinaries().images

        assertEquals(1, images.size)
        assertEquals(0, images[0].imageIndex)
        assertEquals(TargetImage.SLOT_SECONDARY, images[0].slot)
        assertArrayEquals(image, images[0].image.data)
    }

    @Test
    fun `multi core package with slots`() {
        val zip = zip(
            "manifest.json" to manifest(
                """{"type": "application", "image_index": 0, "slot": 0, "file": "app0.bin"}""",
                """{"type": "application", "image_index": 0, "slot": 1, "file": "app1.bin"}""",
                """{"type": "application", "image_index": 1, "file": "net.bin"}""",
            ),
            "app0.bin" to image,
            "app1.bin" to image,
            "net.bin" to otherImage,
        )

        val images = ZipPackage(zip).getBinaries().images

        assertEquals(listOf(0, 0, 1), images.map { it.imageIndex })
        assertEquals(listOf(0, 1, 1), images.map { it.slot })
    }

    @Test
    fun `slots of mcuboot images are assigned in the order of appearance`() {
        val zip = zip(
            "manifest.json" to manifest(
                """{"type": "mcuboot", "file": "a.bin"}""",
                """{"type": "mcuboot", "file": "b.bin"}""",
                """{"type": "application", "file": "app.bin"}""",
            ),
            "a.bin" to image,
            "b.bin" to image,
            "app.bin" to image,
        )
        val pkg = ZipPackage(zip)

        assertEquals(listOf(0, 1), pkg.getMcuBootBinaries()!!.images.map { it.slot })
        assertEquals(listOf(0, 1, 1), pkg.getBinaries().images.map { it.slot })
    }

    @Test
    fun `no mcuboot images gives null`() {
        val zip = zip(
            "manifest.json" to manifest("""{"type": "application", "file": "app.bin"}"""),
            "app.bin" to image,
        )

        assertNull(ZipPackage(zip).getMcuBootBinaries())
    }

    @Test
    fun `suit envelope, cache images and resources`() {
        val envelope = byteArrayOf(1, 2, 3)
        val cache = byteArrayOf(4, 5)
        val resource = byteArrayOf(6)
        val zip = zip(
            "manifest.json" to manifest(
                """{"type": "suit-envelope", "file": "root.suit"}""",
                """{"type": "cache", "partition": 3, "file": "cache.bin"}""",
            ),
            "root.suit" to envelope,
            "cache.bin" to cache,
            "res/extra.bin" to resource,
        )
        val pkg = ZipPackage(zip)

        assertArrayEquals(envelope, pkg.getSuitEnvelope())
        val caches = pkg.getCacheBinaries()!!.images
        assertEquals(1, caches.size)
        assertEquals(3, caches[0].partitionId)
        assertArrayEquals(cache, caches[0].image)
        assertArrayEquals(resource, pkg.getResource("res/extra.bin"))
        assertArrayEquals(resource, pkg.getResource("./res/extra.bin"))
        assertNull(pkg.getResource("missing"))
    }

    @Test
    fun `suit envelope is found by the extension when the type is missing`() {
        val zip = zip(
            "manifest.json" to manifest("""{"file": "root.suit"}"""),
            "root.suit" to byteArrayOf(1),
        )

        assertNotNull(ZipPackage(zip).getSuitEnvelope())
        assertNull(ZipPackage(zip).getCacheBinaries())
    }

    @Test
    fun `no suit envelope in a package with images`() {
        val zip = zip(
            "manifest.json" to manifest("""{"type": "application", "file": "app.bin"}"""),
            "app.bin" to image,
        )

        assertNull(ZipPackage(zip).getSuitEnvelope())
    }

    @Test
    fun `directory entries are ignored`() {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use {
            it.putNextEntry(ZipEntry("firmware/"))
            it.closeEntry()
            it.putNextEntry(ZipEntry("manifest.json"))
            it.write(manifest("""{"type": "application", "file": "firmware/app.bin"}"""))
            it.closeEntry()
            it.putNextEntry(ZipEntry("firmware/app.bin"))
            it.write(image)
            it.closeEntry()
        }

        assertEquals(1, ZipPackage(output.toByteArray()).getBinaries().images.size)
    }

    @Test
    fun `image set of a package with images`() {
        val zip = zip(
            "manifest.json" to manifest("""{"type": "application", "file": "app.bin"}"""),
            "app.bin" to image,
        )

        val images = ZipPackage(zip).getImageSet()

        assertEquals(1, images.images.size)
        assertNull(images.cacheImages)
    }

    @Test
    fun `toImageSet accepts a raw image`() {
        val images = ZipPackage.toImageSet(image)

        assertEquals(1, images.images.size)
        assertArrayEquals(image, images.images[0].image.data)
    }

    @Test
    fun `toImageSet accepts a zip package`() {
        val zip = zip(
            "manifest.json" to manifest("""{"type": "application", "file": "app.bin"}"""),
            "app.bin" to image,
        )

        val images = ZipPackage.toImageSet(zip)

        assertEquals(1, images.images.size)
        assertArrayEquals(image, images.images[0].image.data)
    }

    @Test
    fun `toImageSet rejects other files`() {
        try {
            val _ = ZipPackage.toImageSet(byteArrayOf(1, 2, 3, 4))
            fail("An exception expected")
        } catch (e: McuMgrException) {
            assertEquals("Invalid image file.", e.message)
        }
    }

    @Test
    fun `not a zip file`() {
        assertFails { ZipPackage(byteArrayOf(1, 2, 3, 4)) }
        assertFails { ZipPackage(ByteArray(0)) }
    }

    @Test
    fun `zip without a manifest`() {
        assertFails { ZipPackage(zip("app.bin" to image)) }
    }

    @Test
    fun `invalid manifest`() {
        assertFails { ZipPackage(zip("manifest.json" to "not json".toByteArray())) }
        assertFails { ZipPackage(zip("manifest.json" to """{"files": 1}""".toByteArray())) }
        assertFails { ZipPackage(zip("manifest.json" to manifest("""{"type": "application"}"""))) }
    }

    @Test
    fun `file listed in the manifest is missing in the package`() {
        val zip = zip("manifest.json" to manifest("""{"type": "application", "file": "app.bin"}"""))

        assertFails { ZipPackage(zip).getBinaries() }
    }

    @Test
    fun `file in the manifest is not an image`() {
        val zip = zip(
            "manifest.json" to manifest("""{"type": "application", "file": "app.bin"}"""),
            "app.bin" to byteArrayOf(1, 2, 3, 4),
        )

        try {
            val _ = ZipPackage(zip).getBinaries()
            fail("An exception expected")
        } catch (e: McuMgrException) {
            assertTrue(e.message!!.contains("mcu header"))
        }
    }

    private fun assertFails(block: () -> Any?) {
        try {
            block()
            fail("An exception expected")
        } catch (_: IOException) {
            // Expected.
        }
    }

    private fun manifest(vararg files: String) =
        """{"files": [${files.joinToString(",")}]}""".toByteArray()

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val output = ByteArrayOutputStream()
        ZipOutputStream(output).use { zip ->
            for ((name, content) in files) {
                zip.putNextEntry(ZipEntry(name))
                zip.write(content)
                zip.closeEntry()
            }
        }
        return output.toByteArray()
    }

    private fun resource(name: String): ByteArray =
        this::class.java.classLoader?.getResourceAsStream(name)?.use { it.readBytes() }
            ?: throw IllegalStateException("$name not found")
}
