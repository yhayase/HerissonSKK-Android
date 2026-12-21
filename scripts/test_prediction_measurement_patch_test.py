"""測定専用パッチが通常のソースに適用できることを検査します。"""
from pathlib import Path
import subprocess
import unittest


class PredictionMeasurementPatchTest(unittest.TestCase):
    def test_patch_applies_to_current_sources(self):
        root = Path(__file__).resolve().parents[1]
        patch = root / "scripts/prediction/extended-prediction-measurement.patch"
        result = subprocess.run(
            ["git", "apply", "--check", str(patch)],
            cwd=root, capture_output=True, text=True,
        )
        self.assertEqual(result.returncode, 0, result.stdout + result.stderr)


if __name__ == "__main__":
    unittest.main()
