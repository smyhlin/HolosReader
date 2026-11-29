package com.holos.reader.remote

/** One neutral early policy for Play, Save, settings and the playback worker. */
internal fun blocksRemotePlaybackForAdaptive(
    remoteActive: Boolean,
    localAdaptiveRequested: Boolean,
    explicitlyUseSingle: Boolean,
): Boolean = remoteActive && localAdaptiveRequested && !explicitlyUseSingle

internal fun ReaderServerSettings.needsExplicitSingleVoice(
    endpoint: ReaderServerSettings.Endpoint?,
    localAdaptiveRequested: Boolean,
): Boolean = blocksRemotePlaybackForAdaptive(
    remoteActive = endpoint != null && remoteVoicePlan(endpoint) == null,
    localAdaptiveRequested = localAdaptiveRequested || endpoint != null && adaptiveVoiceWasRequested(endpoint),
    explicitlyUseSingle = endpoint != null && singleVoiceWasChosen(endpoint),
)

internal fun ReaderServerSettings.needsFlashSrChoice(endpoint: ReaderServerSettings.Endpoint?): Boolean =
    endpoint != null && flashSrWasRequested(endpoint) && flashSrFor(endpoint) == null
