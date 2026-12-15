#!/usr/bin/env python3
"""
Qualcomm AI Hub cloud probe for HolosTTS ONNX / TFLite graphs on real Snapdragon devices.

Usage:
  pip install qai-hub
  qai-hub configure --api_token <YOUR_TOKEN>
  python3 tools/qualcomm_ai_hub_probe.py \
      --model /path/to/holos_decoder.onnx \
      --device "Samsung Galaxy S24 (Family)" \
      --target-runtime qnn_dlc

This lets developers verify QNN HTP operator compatibility, graph partitioning
(HTP vs CPU fallback), and latency on real Qualcomm Snapdragon hardware in the
cloud without owning each physical handset.
"""

from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Compile and profile a HolosTTS model on Qualcomm AI Hub cloud Snapdragon devices.",
    )
    parser.add_argument("--model", required=True, type=Path, help="Path to .onnx or .tflite model file")
    parser.add_argument(
        "--device",
        default="Samsung Galaxy S24 (Family)",
        help='Qualcomm AI Hub device name (e.g., "Samsung Galaxy S24 (Family)", "Samsung Galaxy S23 (Family)")',
    )
    parser.add_argument(
        "--target-runtime",
        default="qnn_dlc",
        choices=["qnn_dlc", "qnn_context_binary", "onnx", "tflite"],
        help="Target runtime on Qualcomm AI Hub",
    )
    parser.add_argument(
        "--input-specs",
        default="",
        help='Optional JSON dict of input shapes, e.g. \'{"x": [1, 512, 100]}\'',
    )
    parser.add_argument("--wait", action="store_true", help="Wait for compile + profile jobs and print summary JSON")
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    if not args.model.is_file():
        print(f"Error: model file not found: {args.model}", file=sys.stderr)
        return 2

    try:
        import qai_hub as hub  # type: ignore[import-not-found]
    except ImportError:
        print(
            "Error: qai-hub is not installed. Run:\n"
            "  pip install qai-hub\n"
            "  qai-hub configure --api_token <YOUR_QUALCOMM_AI_HUB_TOKEN>",
            file=sys.stderr,
        )
        return 1

    device = hub.Device(args.device)
    input_specs = json.loads(args.input_specs) if args.input_specs else None

    compile_kwargs = {
        "model": str(args.model),
        "device": device,
        "options": f"--target_runtime {args.target_runtime}",
    }
    if input_specs:
        compile_kwargs["input_specs"] = input_specs

    compile_job = hub.submit_compile_job(**compile_kwargs)
    print(f"Submitted compile job: {compile_job.job_id} ({compile_job.url})")

    if not args.wait:
        print("Use --wait to block until compilation and profiling finish.")
        return 0

    status = compile_job.wait()
    if not status.success:
        print(f"Compile job failed: {status}", file=sys.stderr)
        return 1

    target_model = compile_job.get_target_model()
    profile_job = hub.submit_profile_job(model=target_model, device=device)
    print(f"Submitted profile job: {profile_job.job_id} ({profile_job.url})")
    profile_status = profile_job.wait()
    if not profile_status.success:
        print(f"Profile job failed: {profile_status}", file=sys.stderr)
        return 1

    summary = profile_job.download_profile()
    exec_summary = summary.get("execution_summary", {})
    print(
        json.dumps(
            {
                "device": args.device,
                "target_runtime": args.target_runtime,
                "compile_job_id": compile_job.job_id,
                "profile_job_id": profile_job.job_id,
                "estimated_inference_time_us": exec_summary.get("estimated_inference_time"),
                "first_load_time_us": exec_summary.get("first_load_time"),
                "warm_load_time_us": exec_summary.get("warm_load_time"),
            },
            indent=2,
        )
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
