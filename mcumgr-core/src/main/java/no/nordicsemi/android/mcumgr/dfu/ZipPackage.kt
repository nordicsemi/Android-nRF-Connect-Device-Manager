package no.nordicsemi.android.mcumgr.dfu

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import no.nordicsemi.android.mcumgr.dfu.mcuboot.model.ImageSet
import no.nordicsemi.android.mcumgr.dfu.mcuboot.model.TargetImage
import no.nordicsemi.android.mcumgr.dfu.suit.model.CacheImageSet
import no.nordicsemi.android.mcumgr.exception.McuMgrException
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.zip.ZipInputStream

/**
 * A DFU package: a ZIP file with firmware images and a `manifest.json` describing them.
 *
 * This is the format created by the nRF Connect SDK build system (`dfu_application.zip`) and
 * by Memfault releases built from it. A package may contain:
 * - one or more MCUboot images, one for each core of a multi-core device, optionally for both
 *   slots when the device supports Direct XIP,
 * - a SUIT envelope and the cache images for it,
 * - any other resources that the SUIT manager may request during the upload.
 *
 * The files are matched against the manifest by name. The package is parsed when it is created,
 * all the files are kept in memory.
 *
 * Use [toImageSet] to get the images to be sent using the Image Manager from a file that is
 * either a ZIP package, a single MCUboot image or a standalone SUIT envelope.
 *
 * @param data The content of the ZIP file.
 * @throws IOException When the data is not a ZIP file, the `manifest.json` is missing or invalid,
 * or the package is too large.
 */
class ZipPackage @Throws(IOException::class) constructor(data: ByteArray) {

    /** A file entry from the `manifest.json`. */
    private class ManifestFile(
        /**
         * The file type. Expected values are: `application`, `bin`, `suit-envelope`, `cache`
         * and `mcuboot`. May be missing.
         */
        val type: String?,
        /** The name of the file in the ZIP. */
        val file: String,
        /**
         * The image index, used for multi-core devices. Index 0 is the main (app) core, index 1
         * is the secondary (net) core, etc. It is not present for single-core devices.
         */
        val imageIndex: Int,
        /**
         * The slot where the image is to be sent, or -1 if not given. By default, the image is
         * sent to the secondary slot and swapped to the primary slot after it is confirmed and
         * the device is reset. If the device supports Direct XIP, an image compiled for the
         * secondary slot can be run from there. A package may contain images for both slots.
         */
        val slot: Int,
        /** The target partition ID. This is valid for files of type `cache`. */
        val partition: Int,
    )

    private val manifest: List<ManifestFile>
    private val entries = mutableMapOf<String, ByteArray>()

    init {
        var manifestData: ByteArray? = null
        var total = 0L
        ZipInputStream(ByteArrayInputStream(data)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (entry.isDirectory) continue
                val name = entry.name.normalized()
                val content = zip.readLimited(MAX_PACKAGE_SIZE - total)
                total += content.size
                if (name == MANIFEST) {
                    manifestData = content
                } else {
                    entries[name] = content
                }
            }
        }
        manifest = parse(manifestData ?: throw IOException("$MANIFEST not found"))
    }

    /**
     * Returns the images from all files listed in the manifest.
     *
     * Files without a specified slot are sent to the secondary slot.
     *
     * @return The images, or an empty set if the manifest lists no files.
     * @throws IOException When a file listed in the manifest is missing in the package.
     * @throws McuMgrException When a file is not a valid image.
     */
    @Throws(IOException::class, McuMgrException::class)
    fun getBinaries(): ImageSet = getBinaries(null) ?: ImageSet()

    /**
     * Returns the images of type `mcuboot`, which update the bootloader itself.
     *
     * @return The images, or null if the manifest lists no such files.
     * @throws IOException When a file listed in the manifest is missing in the package.
     * @throws McuMgrException When a file is not a valid image.
     */
    @Throws(IOException::class, McuMgrException::class)
    fun getMcuBootBinaries(): ImageSet? = getBinaries("mcuboot")

    /**
     * Returns the SUIT envelope. This is valid only for SUIT updates.
     *
     * A package may contain many files, but only one SUIT envelope. It is the first file of type
     * `suit-envelope`, or, if there is none, the first file with the `.suit` extension.
     *
     * @return The envelope, or null if the package contains none.
     */
    fun getSuitEnvelope(): ByteArray? {
        val file = manifest.firstOrNull { it.type == "suit-envelope" }
            ?: manifest.firstOrNull { it.file.endsWith(".suit") }
        return file?.let { entries[it.file.normalized()] }
    }

    /**
     * Returns the cache images. They are sent to the device together with the SUIT envelope,
     * before starting the update, and are stored in the cache partitions.
     *
     * @return The cache images, or null if the package contains none.
     * @throws IOException When a file listed in the manifest is missing in the package.
     */
    @Throws(IOException::class)
    fun getCacheBinaries(): CacheImageSet? {
        var cache: CacheImageSet? = null
        for (file in manifest.filter { it.type == "cache" }) {
            if (cache == null) cache = CacheImageSet()
            cache.add(file.partition, content(file))
        }
        return cache
    }

    /**
     * Returns the images to be sent using the Image Manager.
     *
     * If the package contains a SUIT envelope, it is returned together with the cache images
     * (if any). Such a package can be sent using the Image Manager, for example for device
     * recovery. Otherwise, the images listed in the manifest are returned.
     *
     * @throws IOException When a file listed in the manifest is missing in the package.
     * @throws McuMgrException When a file is not a valid image.
     */
    @Throws(IOException::class, McuMgrException::class)
    fun getImageSet(): ImageSet {
        val envelope = getSuitEnvelope() ?: return getBinaries()
        val images = ImageSet().add(envelope)
        getCacheBinaries()?.let { images.set(it.images) }
        return images
    }

    /**
     * Returns the content of a file from the package. This can be used to provide resources
     * requested by the SUIT manager.
     *
     * @param name The name of the file in the ZIP.
     * @return The content of the file, or null if the package contains no such file.
     */
    fun getResource(name: String): ByteArray? = entries[name.normalized()]

    private fun getBinaries(type: String?): ImageSet? {
        var binaries: ImageSet? = null
        // The counter of the bootloader images without a slot.
        var index = 0
        for (file in manifest) {
            if (type != null && type != file.type) continue
            val content = content(file)
            val slot = when {
                file.slot >= 0 -> file.slot
                // Before nRF Connect SDK 3.0 the slot was not given for mcuboot updates.
                // Instead, slots were assigned in the order of appearance in the manifest.
                file.type == "mcuboot" -> index++
                // By default, the image is sent to the secondary slot, even if the slots
                // are later swapped.
                else -> TargetImage.SLOT_SECONDARY
            }
            if (binaries == null) binaries = ImageSet()
            binaries.add(TargetImage(file.imageIndex, slot, content))
        }
        return binaries
    }

    private fun content(file: ManifestFile): ByteArray =
        entries[file.file.normalized()] ?: throw IOException("File not found: ${file.file}")

    companion object {
        private const val MANIFEST = "manifest.json"

        /** Upper limit of the size of all files in the package, to protect against ZIP bombs. */
        private const val MAX_PACKAGE_SIZE = 256L * 1024 * 1024

        /**
         * Returns the images to be sent using the Image Manager from the given file.
         *
         * The file may be a single MCUboot image, a standalone SUIT envelope, or a ZIP package
         * (see [ZipPackage]).
         *
         * @param data The content of the file.
         * @return The images.
         * @throws McuMgrException When the file is none of the above.
         */
        @JvmStatic
        @Throws(McuMgrException::class)
        fun toImageSet(data: ByteArray): ImageSet {
            return try {
                // This supports an MCUboot image and a standalone SUIT envelope.
                ImageSet().add(data)
            } catch (e: McuMgrException) {
                try {
                    ZipPackage(data).getImageSet()
                } catch (_: Exception) {
                    throw McuMgrException("Invalid image file.", e)
                }
            }
        }

        private fun parse(data: ByteArray): List<ManifestFile> {
            val root = try {
                ObjectMapper().readTree(data)
            } catch (e: IOException) {
                throw IOException("Invalid $MANIFEST", e)
            }
            val files = root?.get("files")
            if (files == null || !files.isArray) {
                throw IOException("Invalid $MANIFEST: no files")
            }
            return files.map { node ->
                ManifestFile(
                    type = node.text("type"),
                    file = node.text("file") ?: throw IOException("Invalid $MANIFEST: no file name"),
                    // The numbers may be written as strings.
                    imageIndex = node.path("image_index").asInt(0),
                    slot = node.path("slot").asInt(-1),
                    partition = node.path("partition").asInt(0),
                )
            }
        }

        private fun JsonNode.text(field: String): String? = get(field)?.takeIf { it.isTextual }?.asText()

        /** Removes the leading `./` and `/`, so that the names can be compared. */
        private fun String.normalized(): String = removePrefix("./").trimStart('/')

        /** Reads the current entry. Throws if it has more than [limit] bytes. */
        private fun ZipInputStream.readLimited(limit: Long): ByteArray {
            val output = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var size = 0L
            while (true) {
                val count = read(buffer)
                if (count < 0) break
                size += count
                if (size > limit) throw IOException("The package is too large")
                output.write(buffer, 0, count)
            }
            return output.toByteArray()
        }
    }
}
