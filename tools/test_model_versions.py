"""The runners accept several releases of Oura's models. No model files needed."""
import math
import os
import sqlite3
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

try:
    import torch
except ImportError:
    raise unittest.SkipTest("torch is not installed")

sys.path.insert(0, str(Path(__file__).resolve().parent))
import run_activity_model
import run_cva_model
from _common import resolve_model


class ResolveModelTests(unittest.TestCase):
    def test_first_installed_name_wins(self):
        with tempfile.TemporaryDirectory() as tmp, mock.patch.dict(os.environ, OURA_MODELS_DIR=tmp):
            names = ["new.pt", "mid.pt", "old.pt"]
            self.assertEqual(resolve_model(Path(tmp), names).name, "new.pt")  # none: name the preferred
            (Path(tmp) / "old.pt").touch()
            self.assertEqual(resolve_model(Path(tmp), names).name, "old.pt")
            (Path(tmp) / "mid.pt").touch()
            self.assertEqual(resolve_model(Path(tmp), names).name, "mid.pt")


class ActivitySettingsTests(unittest.TestCase):
    def test_scalars_up_to_3_1_12(self):
        @torch.jit.script
        def model(x, probability_threshold, minimum_duration_minutes, allow_non_wear):
            return x
        model.forward = model
        args = run_activity_model.settings_args(model, 0.5, 10.0)
        self.assertEqual([a.item() for a in args], [0.5, 10.0, 0.0])

    def test_global_settings_row_from_3_1_15(self):
        @torch.jit.script
        def model(x, global_settings):
            return x
        model.forward = model
        (row,) = run_activity_model.settings_args(model, 0.5, 10.0)
        self.assertEqual(tuple(row.shape), (1, 7))
        values = row[0].tolist()
        self.assertEqual([values[0], values[2], values[3]], [0.5, 10.0, 0.0])
        self.assertTrue(all(math.isnan(values[i]) for i in (1, 4, 5, 6)))


class CvaSampleRateTests(unittest.TestCase):
    def segments(self, hz, want_hz):
        """One 1500-sample burst at `hz`, 50 one-byte deltas per event."""
        with tempfile.TemporaryDirectory() as tmp:
            db = Path(tmp) / "oura.db"
            con = sqlite3.connect(db)
            con.execute("CREATE TABLE events (ring_timestamp INTEGER, tag INTEGER, body BLOB)")
            con.executemany("INSERT INTO events VALUES (?, 129, ?)",
                            [(1000 + round(i * 500 / hz), bytes([1] * 50)) for i in range(30)])
            con.commit()
            con.close()
            return run_cva_model.build_segments(db, 0, hz=want_hz)

    def test_50_hz_burst_is_kept(self):
        segs, seg_ts, runs = self.segments(50, 50)
        self.assertEqual((len(segs), seg_ts, runs), (1, [1000], 1))

    def test_faster_ring_is_left_out_of_the_50_hz_model(self):
        self.assertEqual(self.segments(140, 50), ([], [], 1))
        self.assertEqual(len(self.segments(140, None)[0]), 1)


if __name__ == "__main__":
    unittest.main()
