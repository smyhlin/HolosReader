package com.holos.reader.tts

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest

internal object LiteRtBundle {
    const val REVISION = "holostts-litert-5d40fbaa-gpu-v1"
    const val CACHE_REVISION = "$REVISION-hybrid-fp32"
    const val PINNED_UPSTREAM_BASE_URL =
        "https://huggingface.co/patriotyk/HolosTTS/resolve/5d40fbaa99e55ebd3359a161bc86728ffdbd5c5f/litert/"
    private const val USER_AGENT = "HolosReader/6.1 (Android)"
    private val lock = Any()

    internal data class Artifact(val name: String, val bytes: Long, val sha256: String)
    internal val artifacts = listOf(
        Artifact("holos_litert.json", 3743, "a54c994fdb1ce87fc263e5045ba6298357b3be25e8aa263321e54e54f321be00"),
        Artifact("embeddings.bin", 741376, "26756d7449233cd64a6bf2177bc9e14581ecdfc951e5a3462061bd515051b87d"),
        Artifact("voices.bin", 27648, "32a5c037e7cad2f39feff117563a1431732ef81d7ec8b2fe89ee75ed55bb4fb7"),
        Artifact("encoder.tflite", 134214864, "5a6a67a61d1fbb87b8baed1f29b1eb293d89a1b1cf238b8312df7fec7b0f16a5"),
        Artifact("prosody.tflite", 35864624, "4e3dbb0b7aa188ffc1c4897a2359636a721523db46ab027fac25a4237d42ad9c"),
        Artifact("decoder.tflite", 105903088, "58a9d8a1d881145fa33b6bb4c36b84a47417730b3eccef85efa3c49426946251"),
    )

    fun canSelect(context: Context, preferences: ReaderPreferences, model: TtsModelId): Boolean =
        LiteRtRuntime.available && preferences.onnxAccelerator == HolosEngineHolder.EP_LITERT && model != TtsModelId.SUPERTONIC_3 &&
            hasSupportedAbi() && isInstalled(context)

    fun hasSupportedAbi(): Boolean = Build.SUPPORTED_64_BIT_ABIS.any { it == "arm64-v8a" }

    private fun directory(context: Context) = File(context.noBackupFilesDir, REVISION)

    val totalSizeBytes: Long get() = artifacts.sumOf { it.bytes }

    fun deleteInstalled(context: Context) = synchronized(lock) {
        directory(context).deleteRecursively()
    }

    fun isInstalled(context: Context): Boolean = directory(context).let { dir ->
        artifacts.all { spec -> File(dir, spec.name).let { it.isFile && it.length() == spec.bytes } }
    }

    fun openVerified(context: Context): File = synchronized(lock) {
        directory(context).also { dir ->
            for (spec in artifacts) File(dir, spec.name).inputStream().use { verify(spec, it) }
        }
    }

    fun importDirectory(context: Context, uri: Uri) = synchronized(lock) {
        val resolver = context.contentResolver
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
        val columns = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME)
        val required = artifacts.map { it.name }.toSet()
        val documents = resolver.query(children, columns, null, null, null)?.use { rows ->
            buildMap<String, Uri> {
                while (rows.moveToNext()) {
                    val name = rows.getString(1)
                    if (name in required) {
                        if (containsKey(name)) throw IOException("Ambiguous LiteRT bundle")
                        put(name, DocumentsContract.buildDocumentUriUsingTree(uri, rows.getString(0)))
                    }
                }
            }
        } ?: throw IOException("Could not read the LiteRT folder")
        if (documents.keys != required) throw IOException("Incomplete LiteRT bundle")
        stageAndActivate(context) { spec ->
            resolver.openInputStream(documents.getValue(spec.name)) ?: throw IOException("Missing LiteRT asset ${spec.name}")
        }
    }

    /**
     * Stages and atomically activates the pinned 6-file bundle from a local filesystem directory
     * (used by ADB / Firebase Test Lab `--other-files` verification).
     */
    fun importFromLocalDirectory(context: Context, sourceDir: File) = synchronized(lock) {
        require(sourceDir.isDirectory) { "LiteRT source directory does not exist: $sourceDir" }
        for (spec in artifacts) {
            val file = File(sourceDir, spec.name)
            if (!file.isFile) throw IOException("Missing LiteRT asset ${spec.name} in $sourceDir")
        }
        stageAndActivate(context) { spec -> File(sourceDir, spec.name).inputStream() }
    }

    /**
     * Downloads all six pinned upstream LiteRT artifacts into staging, verifies exact byte length
     * and SHA-256 of every file, and atomically activates the bundle while preserving any prior
     * working bundle on error or interruption.
     */
    fun downloadPinnedBundle(
        context: Context,
        baseUrl: String = PINNED_UPSTREAM_BASE_URL,
        onProgress: (index: Int, total: Int, fileName: String) -> Unit = { _, _, _ -> },
    ) = synchronized(lock) {
        val normalizedBase = if (baseUrl.endsWith("/")) baseUrl else "$baseUrl/"
        var index = 0
        stageAndActivate(context) { spec ->
            index += 1
            onProgress(index, artifacts.size, spec.name)
            openHttpStream(normalizedBase + spec.name)
        }
    }

    private fun stageAndActivate(context: Context, openAsset: (Artifact) -> InputStream) {
        val destination = directory(context)
        if (destination.exists() && runCatching { openVerified(context) }.isSuccess) return
        val parent = destination.parentFile ?: context.noBackupFilesDir
        parent.mkdirs()
        val stage = Files.createTempDirectory(parent.toPath(), ".litert-").toFile()
        val previous = File(parent, "${destination.name}.previous")
        try {
            for (spec in artifacts) {
                openAsset(spec).use { from ->
                    File(stage, spec.name).outputStream().use { to -> verify(spec, from, to) }
                }
            }
            // Keep the old generation until all bytes of the replacement have been verified.
            if (previous.exists() && !destination.exists()) previous.renameTo(destination)
            if (destination.exists()) {
                if (previous.exists() && !previous.deleteRecursively()) throw IOException("Cannot retire the prior LiteRT bundle")
                if (!destination.renameTo(previous)) throw IOException("Cannot stage the existing LiteRT bundle")
            }
            if (!stage.renameTo(destination)) {
                if (previous.exists()) previous.renameTo(destination)
                throw IOException("Cannot activate the LiteRT bundle")
            }
            previous.deleteRecursively()
        } finally {
            stage.deleteRecursively()
        }
    }

    private fun openHttpStream(urlStr: String): InputStream {
        var current = urlStr
        repeat(6) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 30_000
                readTimeout = 120_000
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val code = conn.responseCode
            if (code in 300..399) {
                val loc = conn.getHeaderField("Location") ?: throw IOException("Redirect without Location for $current")
                conn.disconnect()
                current = URL(URL(current), loc).toString()
            } else if (code in 200..299) {
                return conn.inputStream
            } else {
                conn.disconnect()
                throw IOException("HTTP $code downloading $current")
            }
        }
        throw IOException("Too many redirects downloading $urlStr")
    }

    private fun verify(spec: Artifact, input: InputStream, output: OutputStream? = null) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var bytes = 0L
        while (true) {
            if (Thread.currentThread().isInterrupted) throw java.io.InterruptedIOException()
            val count = input.read(buffer)
            if (count < 0) break
            bytes += count
            if (bytes > spec.bytes) throw IOException("Invalid LiteRT asset length")
            digest.update(buffer, 0, count)
            output?.write(buffer, 0, count)
        }
        val sha = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        if (bytes != spec.bytes || sha != spec.sha256) throw IOException("LiteRT asset did not match the pinned release")
    }
}
