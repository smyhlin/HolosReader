package com.holos.reader.remote

internal data class ReaderVoiceEnrollment(
    val maxBytes: Int,
    val minSeconds: Int,
    val maxSeconds: Int,
    val minSampleRate: Int,
    val maxSampleRate: Int,
) {
    init {
        require(maxBytes in 44..(16 * 1024 * 1024))
        require(minSeconds in 1..maxSeconds && maxSeconds <= 60)
        require(minSampleRate in 8_000..maxSampleRate && maxSampleRate <= 192_000)
    }

    fun encode(): String = listOf(maxBytes, minSeconds, maxSeconds, minSampleRate, maxSampleRate).joinToString(":")

    companion object {
        fun decode(value: String?): ReaderVoiceEnrollment? = runCatching {
            val fields = value?.split(':')?.map(String::toInt) ?: return null
            require(fields.size == 5)
            ReaderVoiceEnrollment(fields[0], fields[1], fields[2], fields[3], fields[4])
        }.getOrNull()
    }
}

internal fun isPrivateServerVoice(id: String): Boolean {
    val suffix = id.removePrefix("holos-private-")
    return suffix != id && suffix.length == 32 && suffix.all { it in '0'..'9' || it in 'a'..'f' }
}
