package com.holos.reader.tts

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class CustomVoiceLoaderNpyTest {

    private val values = FloatArray(CustomVoiceLoader.VOICE_DIM) { (it + 1).toFloat() }

    @Test
    fun readsVersionOneAndTwoFloat32Vectors() {
        for (version in 1..2) {
            val bytes = npy(
                version = version,
                descriptor = "<f4",
                payload = float32Payload(values, ByteOrder.LITTLE_ENDIAN),
            )

            assertArrayEquals(values, CustomVoiceLoader.parseVoiceBytes(bytes), 0f)
        }
    }

    @Test
    fun honorsNativeAndSwappedByteOrder() {
        val native = npy(
            version = 1,
            descriptor = "=f4",
            payload = float32Payload(values, ByteOrder.nativeOrder()),
        )
        val swapped = npy(
            version = 2,
            descriptor = ">f4",
            payload = float32Payload(values, ByteOrder.BIG_ENDIAN),
        )

        assertArrayEquals(values, CustomVoiceLoader.parseVoiceBytes(native), 0f)
        assertArrayEquals(values, CustomVoiceLoader.parseVoiceBytes(swapped), 0f)
    }

    @Test
    fun keepsRawBinaryInputLittleEndian() {
        val bytes = float32Payload(values, ByteOrder.LITTLE_ENDIAN)

        assertArrayEquals(values, CustomVoiceLoader.parseVoiceBytes(bytes), 0f)
    }

    @Test
    fun rejectsNonFloat32Dtypes() {
        val float64 = npy(1, "<f8", payload = ByteArray(CustomVoiceLoader.VOICE_DIM * 8))
        val int32 = npy(2, "<i4", payload = ByteArray(CustomVoiceLoader.VOICE_DIM * 4))

        for (bytes in listOf(float64, int32)) {
            val error = assertThrows(IllegalArgumentException::class.java) {
                CustomVoiceLoader.parseVoiceBytes(bytes)
            }
            assertTrue(error.message.orEmpty().contains("float32"))
        }
    }

    @Test
    fun rejectsUnexpectedShapeAndPayloadLength() {
        val payload = float32Payload(values, ByteOrder.LITTLE_ENDIAN)
        val wrongCount = npy(1, "<f4", shape = "(255,)", payload = payload)
        val wrongRank = npy(2, "<f4", shape = "(128, 2)", payload = payload)
        val malformedTuple = npy(1, "<f4", shape = "(256)", payload = payload)
        val truncated = npy(1, "<f4", payload = payload.copyOf(payload.size - 1))
        val extra = npy(2, "<f4", payload = payload + byteArrayOf(0))

        for (bytes in listOf(wrongCount, wrongRank, malformedTuple, truncated, extra)) {
            assertThrows(IllegalArgumentException::class.java) {
                CustomVoiceLoader.parseVoiceBytes(bytes)
            }
        }
    }

    @Test
    fun rejectsUnsupportedNpyVersionsAndTruncatedHeaders() {
        val unsupportedVersion = npy(
            version = 3,
            descriptor = "<f4",
            payload = float32Payload(values, ByteOrder.LITTLE_ENDIAN),
        )
        val valid = npy(
            version = 1,
            descriptor = "<f4",
            payload = float32Payload(values, ByteOrder.LITTLE_ENDIAN),
        )

        assertThrows(IllegalArgumentException::class.java) {
            CustomVoiceLoader.parseVoiceBytes(unsupportedVersion)
        }
        assertThrows(IllegalArgumentException::class.java) {
            CustomVoiceLoader.parseVoiceBytes(valid.copyOf(11))
        }
    }

    @Test
    fun invalidImportLeavesExistingVoiceFilesUntouched() {
        val dir = Files.createTempDirectory("holos_npy_import_").toFile()
        try {
            val existing = CustomVoiceLoader.saveCustomVoice(dir, "Existing", values)
            val originalBytes = existing.readBytes()
            val invalidFloat64 = npy(1, "<f8", payload = ByteArray(CustomVoiceLoader.VOICE_DIM * 8))

            assertThrows(IllegalArgumentException::class.java) {
                CustomVoiceLoader.importCustomVoice(dir, "Incoming", invalidFloat64)
            }

            assertArrayEquals(originalBytes, existing.readBytes())
            assertEquals(listOf("custom:Existing"), CustomVoiceLoader.listCustomVoices(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun r784_rejects1024ByteAndNeighborNumPyArraysWithoutWritingFiles() {
        val dir = Files.createTempDirectory("holos_r784_invalid_").toFile()
        try {
            val existing = CustomVoiceLoader.saveCustomVoice(dir, "Existing", values)
            val existingBytes = existing.readBytes()

            val npy223 = npy128("<f4", "(223,)", float32Payload(FloatArray(223) { (it + 1).toFloat() }, ByteOrder.LITTLE_ENDIAN))
            val npy224 = npy128("<f4", "(224,)", float32Payload(FloatArray(224) { (it + 1).toFloat() }, ByteOrder.LITTLE_ENDIAN))
            val npy225 = npy128("<f4", "(225,)", float32Payload(FloatArray(225) { (it + 1).toFloat() }, ByteOrder.LITTLE_ENDIAN))
            val double112 = npy128("<f8", "(112,)", float64Payload(DoubleArray(112) { (it + 1).toDouble() }, ByteOrder.LITTLE_ENDIAN))

            assertEquals(1024, npy224.size)
            assertEquals(1024, double112.size)

            val shapeCases = listOf(
                "223.npy" to npy223,
                "224.npy" to npy224,
                "224.bin" to npy224,
                "225.npy" to npy225,
            )
            for ((fileName, bytes) in shapeCases) {
                val err = assertThrows("Expected rejection for $fileName", IllegalArgumentException::class.java) {
                    CustomVoiceLoader.importCustomVoice(dir, fileName.substringBeforeLast('.'), bytes, sourceName = fileName)
                }
                assertTrue("Unexpected message for $fileName: ${err.message}", err.message.orEmpty().contains(".npy"))
                val errNoName = assertThrows("Expected rejection for $fileName (no sourceName)", IllegalArgumentException::class.java) {
                    CustomVoiceLoader.importCustomVoice(dir, fileName.substringBeforeLast('.'), bytes)
                }
                assertTrue("Unexpected message for $fileName (no sourceName): ${errNoName.message}", errNoName.message.orEmpty().contains(".npy"))
            }

            val doubleErr = assertThrows(IllegalArgumentException::class.java) {
                CustomVoiceLoader.importCustomVoice(dir, "double", double112, sourceName = "double.npy")
            }
            assertTrue("Unexpected message for double.npy: ${doubleErr.message}", doubleErr.message.orEmpty().contains("float32"))
            val doubleErrNoName = assertThrows(IllegalArgumentException::class.java) {
                CustomVoiceLoader.importCustomVoice(dir, "double", double112)
            }
            assertTrue("Unexpected message for double.npy (no sourceName): ${doubleErrNoName.message}", doubleErrNoName.message.orEmpty().contains("float32"))

            assertArrayEquals(existingBytes, existing.readBytes())
            assertEquals(listOf("custom:Existing"), CustomVoiceLoader.listCustomVoices(dir))
            assertEquals(listOf(existing.name), dir.list()?.sorted())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun r784_roundTripsValidNpyRawControlsAndPyTorchArchive() {
        val dir = Files.createTempDirectory("holos_r784_valid_").toFile()
        try {
            // 1. Valid 256-value float32 .npy (128-byte header)
            val validNpy = npy128("<f4", "(256,)", float32Payload(values, ByteOrder.LITTLE_ENDIAN))
            val savedNpy = CustomVoiceLoader.importCustomVoice(dir, "ValidNpy", validNpy)
            assertArrayEquals(values, CustomVoiceLoader.loadCustomVoiceVector(dir, CustomVoiceLoader.canonicalVoiceId(savedNpy)), 0f)

            // 2. Raw control.bin (1024 bytes)
            val controlBin = float32Payload(values, ByteOrder.LITTLE_ENDIAN)
            assertEquals(1024, controlBin.size)
            val savedControl = CustomVoiceLoader.importCustomVoice(dir, "ControlBin", controlBin)
            assertArrayEquals(values, CustomVoiceLoader.loadCustomVoiceVector(dir, CustomVoiceLoader.canonicalVoiceId(savedControl)), 0f)

            // 3. Raw rawprefix.bin starting with 50 4B 80 3F (0x3F804B50)
            val rawPrefixValues = values.copyOf().apply { this[0] = Float.fromBits(0x3F804B50) }
            val rawPrefixBin = float32Payload(rawPrefixValues, ByteOrder.LITTLE_ENDIAN)
            assertEquals(0x50.toByte(), rawPrefixBin[0])
            assertEquals(0x4B.toByte(), rawPrefixBin[1])
            assertEquals(0x80.toByte(), rawPrefixBin[2])
            assertEquals(0x3F.toByte(), rawPrefixBin[3])
            val savedRawPrefix = CustomVoiceLoader.importCustomVoice(dir, "RawPrefix", rawPrefixBin)
            assertArrayEquals(rawPrefixValues, CustomVoiceLoader.loadCustomVoiceVector(dir, CustomVoiceLoader.canonicalVoiceId(savedRawPrefix)), 0f)

            // 4. Real PyTorch .pt ZIP archive containing archive/data/0
            val ptBytes = ptArchive("archive/data/0", controlBin)
            val savedPt = CustomVoiceLoader.importCustomVoice(dir, "ValidPt", ptBytes)
            assertArrayEquals(values, CustomVoiceLoader.loadCustomVoiceVector(dir, CustomVoiceLoader.canonicalVoiceId(savedPt)), 0f)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun r784_usesSourceExtensionToDisambiguateRawAndRejectMisnamedFiles() {
        val dir = Files.createTempDirectory("holos_r784_ext_").toFile()
        try {
            // Raw 1024-byte float32 whose first 4 bytes literally match PK\x03\x04 (0x04034B50)
            val zipMagicRawValues = values.copyOf().apply { this[0] = Float.fromBits(0x04034B50) }
            val zipMagicRawBytes = float32Payload(zipMagicRawValues, ByteOrder.LITTLE_ENDIAN)
            assertEquals(0x50.toByte(), zipMagicRawBytes[0])
            assertEquals(0x4B.toByte(), zipMagicRawBytes[1])
            assertEquals(0x03.toByte(), zipMagicRawBytes[2])
            assertEquals(0x04.toByte(), zipMagicRawBytes[3])

            // Without sourceName, PK\x03\x04 is treated as a ZIP archive and rejected
            assertThrows(IllegalArgumentException::class.java) {
                CustomVoiceLoader.parseVoiceBytes(zipMagicRawBytes)
            }

            // With .bin sourceName from the picker, it round-trips exactly
            val savedRaw = CustomVoiceLoader.importCustomVoice(dir, "ZipMagicRaw", zipMagicRawBytes, sourceName = "ZipMagicRaw.bin")
            assertArrayEquals(zipMagicRawValues, CustomVoiceLoader.loadCustomVoiceVector(dir, CustomVoiceLoader.canonicalVoiceId(savedRaw)), 0f)

            // Misnamed 1024-byte raw bytes with .npy or .pt extension must fail rather than parse as raw
            val plainRaw = float32Payload(values, ByteOrder.LITTLE_ENDIAN)
            assertThrows(IllegalArgumentException::class.java) {
                CustomVoiceLoader.importCustomVoice(dir, "BadNpy", plainRaw, sourceName = "BadNpy.npy")
            }
            assertThrows(IllegalArgumentException::class.java) {
                CustomVoiceLoader.importCustomVoice(dir, "BadPt", plainRaw, sourceName = "BadPt.pt")
            }

            // Corrupt 1024-byte .pt starting with PK\x03\x04 must fail as IllegalArgumentException
            val corruptZip = ByteArray(1024).apply {
                this[0] = 0x50; this[1] = 0x4B; this[2] = 0x03; this[3] = 0x04
            }
            assertThrows(IllegalArgumentException::class.java) {
                CustomVoiceLoader.importCustomVoice(dir, "CorruptPt", corruptZip, sourceName = "CorruptPt.pt")
            }

            // Valid 1024-byte .pt archive (ZIP header checked before raw 1024-byte fallback)
            val constantValues = FloatArray(CustomVoiceLoader.VOICE_DIM) { 0.5f }
            val constantPt1024 = ptArchiveExactSize("archive/data/0", float32Payload(constantValues, ByteOrder.LITTLE_ENDIAN), 1024)
            assertNotNull(constantPt1024)
            assertEquals(1024, constantPt1024!!.size)
            val savedPt1024 = CustomVoiceLoader.importCustomVoice(dir, "Pt1024", constantPt1024)
            assertArrayEquals(constantValues, CustomVoiceLoader.loadCustomVoiceVector(dir, CustomVoiceLoader.canonicalVoiceId(savedPt1024)), 0f)

            // Only the two valid imports created files
            assertEquals(listOf("custom:Pt1024", "custom:ZipMagicRaw"), CustomVoiceLoader.listCustomVoices(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun npy128(descriptor: String, shape: String, payload: ByteArray): ByteArray {
        val prefixSize = 10
        val headerTarget = 128 - prefixSize
        val base = "{'descr': '$descriptor', 'fortran_order': False, 'shape': $shape, }"
        val baseBytes = base.toByteArray(Charsets.US_ASCII)
        val paddingSize = headerTarget - baseBytes.size - 1
        assertTrue("Header exceeds 128 bytes: ${baseBytes.size}", paddingSize >= 0)
        val header = baseBytes + ByteArray(paddingSize) { ' '.code.toByte() } + byteArrayOf('\n'.code.toByte())
        val prefix = ByteBuffer.allocate(prefixSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x93.toByte())
            put("NUMPY".toByteArray(Charsets.US_ASCII))
            put(1.toByte())
            put(0.toByte())
            putShort(header.size.toShort())
        }.array()
        return prefix + header + payload
    }

    private fun float64Payload(values: DoubleArray, order: ByteOrder): ByteArray =
        ByteBuffer.allocate(values.size * Double.SIZE_BYTES).order(order).apply {
            values.forEach { putDouble(it) }
        }.array()

    private fun ptArchive(entryName: String, rawBytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            val crc = CRC32().apply { update(rawBytes) }
            zos.putNextEntry(ZipEntry(entryName).apply {
                method = ZipEntry.STORED
                size = rawBytes.size.toLong()
                compressedSize = rawBytes.size.toLong()
                this.crc = crc.value
            })
            zos.write(rawBytes)
            zos.closeEntry()
        }
        return out.toByteArray()
    }

    private fun ptArchiveExactSize(entryName: String, rawBytes: ByteArray, targetSize: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            zos.putNextEntry(ZipEntry(entryName))
            zos.write(rawBytes)
            zos.closeEntry()
        }
        val base = out.toByteArray()
        if (base.size > targetSize) return null
        val pad = targetSize - base.size
        // Extend the trailing EOCD zip comment length (last 2 bytes of standard EOCD) and append zero padding.
        val eocdOffset = base.size - 22
        if (eocdOffset < 0 || base[eocdOffset] != 0x50.toByte() || base[eocdOffset + 1] != 0x4B.toByte() ||
            base[eocdOffset + 2] != 0x05.toByte() || base[eocdOffset + 3] != 0x06.toByte()
        ) return null
        val padded = base.copyOf(targetSize)
        ByteBuffer.wrap(padded).order(ByteOrder.LITTLE_ENDIAN).putShort(eocdOffset + 20, pad.toShort())
        return padded
    }

    private fun npy(
        version: Int,
        descriptor: String,
        shape: String = "(256,)",
        payload: ByteArray,
    ): ByteArray {
        val headerText = "{'descr': '$descriptor', 'fortran_order': False, 'shape': $shape, }"
        val headerContent = headerText.toByteArray(Charsets.US_ASCII)
        val prefixSize = if (version == 1) 10 else 12
        val paddingSize = (16 - ((prefixSize + headerContent.size + 1) % 16)) % 16
        val header = headerContent + ByteArray(paddingSize) { ' '.code.toByte() } + byteArrayOf('\n'.code.toByte())
        val prefix = ByteBuffer.allocate(prefixSize).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(0x93.toByte())
            put("NUMPY".toByteArray(Charsets.US_ASCII))
            put(version.toByte())
            put(0.toByte())
            if (version == 1) putShort(header.size.toShort()) else putInt(header.size)
        }.array()

        return prefix + header + payload
    }

    private fun float32Payload(values: FloatArray, order: ByteOrder): ByteArray =
        ByteBuffer.allocate(values.size * Float.SIZE_BYTES).order(order).apply {
            values.forEach { putFloat(it) }
        }.array()
}
