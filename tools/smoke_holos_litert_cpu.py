"""Opt-in host inference check for the upstream HolosTTS LiteRT export."""

import argparse
import hashlib
import json
from importlib.metadata import version
from pathlib import Path
from time import perf_counter

ASSETS_SHA256 = {
    "holos_litert.json": "a54c994fdb1ce87fc263e5045ba6298357b3be25e8aa263321e54e54f321be00",
    "embeddings.bin": "26756d7449233cd64a6bf2177bc9e14581ecdfc951e5a3462061bd515051b87d",
    "voices.bin": "32a5c037e7cad2f39feff117563a1431732ef81d7ec8b2fe89ee75ed55bb4fb7",
    "encoder.tflite": "5a6a67a61d1fbb87b8baed1f29b1eb293d89a1b1cf238b8312df7fec7b0f16a5",
    "prosody.tflite": "4e3dbb0b7aa188ffc1c4897a2359636a721523db46ab027fac25a4237d42ad9c",
    "decoder.tflite": "58a9d8a1d881145fa33b6bb4c36b84a47417730b3eccef85efa3c49426946251",
}
SYNTHETIC_PHONEMES = "ˈbudj ˈɫaskɐ, zɐteɫefoˈnui̯te meˈnji ˈzau̯trɐ."


def verify_assets(directory):
    for name, expected in ASSETS_SHA256.items():
        with (directory / name).open("rb") as asset:
            actual = hashlib.file_digest(asset, "sha256").hexdigest()
        if actual != expected:
            raise ValueError(f"Wrong SHA-256 for {name}: {actual}")


def smoke(directory):
    import numpy as np
    from holos_litert import HolosTTS

    start = perf_counter()
    model = HolosTTS(directory, gpu=False, threads=4, seed=0)
    load_seconds = perf_counter() - start
    if model.sample_rate != 24_000:
        raise ValueError(f"Expected 24 kHz PCM, got {model.sample_rate} Hz")

    results = []
    for phonemes in (SYNTHETIC_PHONEMES, " ".join([SYNTHETIC_PHONEMES] * 4)):
        start = perf_counter()
        stream = model.stream(phonemes, trim_silence=False, noise=False)
        first = next(stream)
        first_chunk_seconds = perf_counter() - start
        chunks = [first, *stream]
        stream_seconds = perf_counter() - start
        whole = model.generate(phonemes, noise=False)
        for pcm in [*chunks, whole]:
            if pcm.ndim != 1 or pcm.dtype != np.float32 or not pcm.size or not np.isfinite(pcm).all():
                raise ValueError("Expected a non-empty, finite mono float32 PCM buffer")
        audio = np.concatenate(chunks)
        if not np.any(np.abs(audio) > 1e-3):
            raise ValueError("The streamed utterance is silent")
        if len(chunks) < 2 or chunks[0].size != model.sample_rate:
            raise ValueError("Expected a one-second first chunk followed by more PCM")
        if audio.shape != whole.shape:
            raise ValueError("Streaming and whole-utterance renders produced different sample counts")
        # The two paths use different decoder windows. Allow small numeric differences.
        np.testing.assert_allclose(audio, whole, atol=0.02, rtol=0)
        results.append({
            "chunk_samples": [chunk.size for chunk in chunks],
            "audio_seconds": audio.size / model.sample_rate,
            "first_chunk_seconds_after_load": round(first_chunk_seconds, 4),
            "stream_seconds_after_load": round(stream_seconds, 4),
            "stream_vs_whole_peak_delta": round(float(np.max(np.abs(audio - whole))), 6),
        })
    if max(results[1]["chunk_samples"]) != 4 * model.sample_rate:
        raise ValueError("The long input did not exercise the four-second decoder path")
    return {
        "runtime_version": version("ai-edge-litert"),
        "requested_accelerator": "CPU only",
        "sample_rate_hz": model.sample_rate,
        "load_seconds": round(load_seconds, 4),
        "renders": results,
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("asset_dir", type=Path, help="Directory containing the six pinned upstream files")
    args = parser.parse_args()
    verify_assets(args.asset_dir)
    print(json.dumps(smoke(args.asset_dir), indent=2))


if __name__ == "__main__":
    main()
