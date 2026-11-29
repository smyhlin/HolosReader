import io
import json
import tempfile
import unittest
from contextlib import redirect_stdout
from pathlib import Path

from tools.summarize_onnx_provider_profile import main, summarize


def kernel(provider, duration=2):
    args = {"provider": provider} if provider else {}
    return {"cat": "Node", "ph": "X", "name": "private_graph_node_kernel_time", "dur": duration, "args": args}


class ProviderProfileTest(unittest.TestCase):
    def test_counts_executed_kernel_events_and_ignores_setup_events(self):
        profile = {"traceEvents": [
            kernel("QNNExecutionProvider", 3),
            kernel("CPUExecutionProvider", 5),
            kernel("QNNExecutionProvider", 7),
            {"cat": "Node", "ph": "X", "name": "node_fence_before", "args": {"provider": "QNNExecutionProvider"}},
            {"cat": "Session", "ph": "X", "name": "initialization"},
        ]}
        self.assertEqual(summarize(profile), {
            "QNNExecutionProvider": {"event_count": 2, "duration_us": 10},
            "CPUExecutionProvider": {"event_count": 1, "duration_us": 5},
        })

    def test_exclusive_gate_rejects_fallback_empty_and_unattributed_events(self):
        cases = (
            ([kernel("QNNExecutionProvider")], 0),
            ([kernel("QNNExecutionProvider"), kernel("CPUExecutionProvider")], 2),
            ([kernel("QNNExecutionProvider"), kernel(None)], 2),
            ([kernel("CPUExecutionProvider")], 2),
            ([], 2),
        )
        with tempfile.TemporaryDirectory() as directory:
            trace = Path(directory) / "profile.json"
            for profile, code in cases:
                with self.subTest(profile=profile):
                    trace.write_text(json.dumps(profile), encoding="utf-8")
                    with redirect_stdout(io.StringIO()) as summary:
                        self.assertEqual(main([str(trace), "--require-exclusive", "QNNExecutionProvider"]), code)
                    self.assertNotIn("private_graph_node", summary.getvalue())

    def test_unrecognized_provider_values_are_unattributed(self):
        self.assertEqual(summarize([kernel("/path/to/private/model")]), {
            "Unknown": {"event_count": 1, "duration_us": 2},
        })
