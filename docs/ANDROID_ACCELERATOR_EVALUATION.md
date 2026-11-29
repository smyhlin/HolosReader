# Android accelerator evaluation (#141)

This evaluation starts from the ONNX Runtime 1.31.1 Android dependency in the reader. The playback path and its NNAPI → XNNPACK → CPU initialization fallback remain as shipped. The local AAR inspected for this task exposes the Java `addQnn` API and contains the two ORT libraries for arm64. It provides no bundled Qualcomm HTP runtime libraries. The presence of the Java method gives no evidence of a usable QNN backend.

| Candidate | Evidence | Required before enabling in the reader |
| --- | --- | --- |
| ORT QNN HTP on Snapdragon 855 | Qualcomm documents the Hexagon 690 DSP and tensor accelerator. Android QNN HTP runtime and driver compatibility remain unverified. | A compatible ORT Android build and licensed QNN host/DSP libraries, a supported driver, and a successful inference trace on hardware. |
| LiteRT Qualcomm NPU on Snapdragon 855 | Snapdragon 855 is absent from Google's published CompiledModel SoC list for this path. | An explicitly compatible runtime and driver plus a tested LiteRT artifact. Keep this device out of any initial enablement list. |
| Upstream Holos LiteRT | The pinned three-graph export generated 24 kHz PCM on Linux CPU with LiteRT 2.4.1. See the host smoke below. | Qualify Android CPU and Adreno separately. Establish waveform and voice compatibility with the reader models. |
| Holos ONNX FP32 and INT8 | The reader opens separate ONNX graphs for encoder, prosody, source and decoder. | Validate each graph and representative short and long inputs. Pay particular attention to the decoder's changing window shapes. |
| Supertonic 3 | The reader opens separate ONNX graphs for duration, text encoding, vector estimation and vocoding. | Validate each graph, the iterative estimator and representative lengths. |
| FlashSR, Emotion, Contextual Stress FP16/INT8 and Voice Encoder | Downloadable ONNX artifacts with independent model contracts. | Qualify each graph and precision separately. Validate FlashSR timing and waveform continuity in addition to successful inference. |
| Bundled accentor-lite | A real host CPU smoke test completed with ORT 1.32.0 using the app's `sequences` int64 tensor shape `[1, 29]`. The `logits` output was finite with shape `[1, 29]`. ORT recorded 20 CPU kernel events. | Treat this as the CPU control for profiling. An Android accelerator run and an exported LiteRT counterpart are still needed. |

The reader's downloadable ONNX bundles are inputs to ORT. The separate upstream HolosTTS LiteRT bundle uses its own static signatures, embedding tables, voice data and decoder windows. Supertonic, reader add-ons and accentor still need their own LiteRT exports and compatibility checks. [LiteRT model conversion](https://developers.google.com/edge/litert/conversion/overview) · [LiteRT Qualcomm CompiledModel requirements](https://developers.google.com/edge/litert/next/qualcomm) · [Qualcomm Snapdragon 855 product brief](https://www.qualcomm.com/content/dam/qcomm-martech/dm-assets/documents/prod_brief_qcom_sd855.pdf)

## Opt-in HolosTTS LiteRT host smoke

The six files in the pinned `litert/` directory total 276,755,343 bytes. The upstream model card labels the model MIT. The smoke script verifies SHA-256 for all six files, including the three graphs, before it loads the model. No weights are packaged with the reader. [Pinned HolosTTS assets](https://huggingface.co/patriotyk/HolosTTS/tree/5d40fbaa99e55ebd3359a161bc86728ffdbd5c5f/litert) · [HolosTTS model card](https://huggingface.co/patriotyk/HolosTTS)

From the reader repository, use Python 3.12 and a scratch directory outside the checkout.

```sh
scratch="$(mktemp -d)"
python3 -m venv "$scratch/venv"
"$scratch/venv/bin/pip" install 'ai-edge-litert==2.4.1' 'numpy==2.5.5'
git clone https://github.com/patriotyk/HolosTTS.git "$scratch/upstream"
git -C "$scratch/upstream" checkout --detach 86c5b32cbb217ca030a15f8331f36ea9b85ff7d5
mkdir "$scratch/assets"
asset_base=https://huggingface.co/patriotyk/HolosTTS/resolve/5d40fbaa99e55ebd3359a161bc86728ffdbd5c5f/litert
for asset in holos_litert.json embeddings.bin voices.bin encoder.tflite prosody.tflite decoder.tflite; do
  curl --fail --silent --show-error --location "$asset_base/$asset" -o "$scratch/assets/$asset" || exit 1
done
PYTHONPATH="$scratch/upstream/holos_litert/python/src" \
  "$scratch/venv/bin/python" tools/smoke_holos_litert_cpu.py "$scratch/assets"
```

The script runs the upstream Python `CompiledModel` path with CPU as the sole accelerator and four threads. The runtime reported the XNNPACK CPU delegate. The synthetic renders run encoder, prosody and decoder, including the one-second and four-second streaming windows. Both returned finite, non-silent mono float32 at 24 kHz. Streamed and whole-utterance sample counts matched. The sample tolerance in this smoke applies only to these two fixed inputs. [Pinned upstream inference source](https://github.com/patriotyk/HolosTTS/blob/86c5b32cbb217ca030a15f8331f36ea9b85ff7d5/holos_litert/python/src/holos_litert/inference.py)

| Synthetic render | Samples by streaming chunk | PCM duration | First chunk after load | Stream wall time | Peak difference vs. whole utterance |
| --- | --- | --- | --- | --- | --- |
| Short | 24,000 / 24,000 / 16,800 | 2.700 s | 0.420 s | 0.850 s | 0.003604 |
| Long | 24,000 / 96,000 / 96,000 / 37,800 | 10.575 s | 0.630 s | 2.166 s | <0.000001 |

Graph load in this x86-64 Linux run was 4.433 s. Android performance requires separate timings. A GPU-only attempt to compile the encoder on this host stopped before inference when Vulkan found no driver and WebGPU found no adapters.

The upstream Kotlin demo declares compile SDK 37, min SDK 29 and LiteRT plus LiteRT GPU 2.3.2. Its `CompiledModel.Options(GPU, CPU)` selects OpenCL and permits CPU fallback. This environment has Android SDK 35 and no Android Adreno/OpenCL or Qualcomm HTP target. A future diagnostic run needs a compatible Android runtime and GPU driver, with per-graph execution evidence to distinguish GPU work from fallback. The downloaded `litert-api:2.3.2` AAR uses Kotlin metadata 2.4.0. The reader's Kotlin 2.0.21 compiler rejected the upstream reference source when compiled against that AAR and Android SDK 35. An isolated compile of the pinned Kotlin source against SDK 35 succeeded with Kotlin 2.4.0 and the published LiteRT 2.3.2 Android AARs. The resulting reference classes, API and standard library produced API 29 DEX with D8 from R8 9.1.29 and zero warnings. SDK build-tools 35 D8 warned that its metadata support stops at Kotlin 2.1. These checks used a scratch toolchain and provide build evidence only. Integration still needs a compatible app toolchain and Android inference. [Android Kotlin compiler compatibility](https://developer.android.com/build/kotlin-support) Snapdragon 855 is outside Google's listed LiteRT Qualcomm HTP targets. Adreno OpenCL and Android CPU remain separate qualification paths. [Pinned Kotlin demo source](https://github.com/patriotyk/HolosTTS/blob/86c5b32cbb217ca030a15f8331f36ea9b85ff7d5/holos_litert/kotlin/holos-litert/src/main/kotlin/com/holos/tts/HolosLiteRt.kt) · [Pinned demo build](https://github.com/patriotyk/HolosTTS/blob/86c5b32cbb217ca030a15f8331f36ea9b85ff7d5/holos_litert/kotlin/holos-litert/build.gradle)

## Qualification gates

1. Use an isolated ARM64 Android QNN build with the supported QNN SDK and hardware. Verify `OrtEnvironment.getAvailableProviders()` includes QNN. Pass the explicitly selected HTP backend in the provider options and set `session.disable_cpu_ep_fallback=1` for the strict qualification run. Execute real inputs and check output shapes, values and speech. Save the ORT node profile and collect QNN backend profiling evidence to identify HTP execution. [ORT Android build](https://onnxruntime.ai/docs/build/android.html) · [QNN provider and profiling](https://onnxruntime.ai/docs/execution-providers/QNN-ExecutionProvider.html)
2. Summarize each graph's ORT trace with `python3 tools/summarize_onnx_provider_profile.py TRACE.json --require-exclusive QNNExecutionProvider`. The command rejects an empty trace, CPU execution and unattributed kernel events. It prints aggregate kernel counts and durations. Counts are runtime events and may include repeated executions or fused partitions. QNN assignment in this summary still requires separate evidence of the selected and active hardware backend. [ORT profiling format](https://onnxruntime.ai/docs/performance/tune-performance/profiling-tools.html)
3. For Android LiteRT, start with the verified upstream export. Run CPU and OpenCL separately on the Android target. Capture delegate or CompiledModel traces that identify the backend and the partitions it executed. Use a listed SoC for initial Qualcomm HTP qualification. Compare output shape, waveform or logits with the appropriate CPU control before testing end-to-end narration. [LiteRT NPU execution](https://developers.google.com/edge/litert/next/npu)
4. Compare cold and warm first PCM, sustained generation, underruns, recovery, memory and thermal behavior against NNAPI and XNNPACK. Match text, speed, audio route, add-ons and initial conditions. Test a missing artifact, unavailable provider and inference failure while preserving reading position and correctly reporting the path in use. Gate any later enablement by the verified device, runtime and graph combination.

Qualifying one export leaves the other engines, model variants and add-ons open. Android QNN and Android LiteRT execution still require on-target evidence.
