import unittest

from qwen3_tts_adapter import (
    MAX_SEGMENT_CHARS,
    Qwen3TTSError,
    Qwen3TTSAdapter,
    validate_segment_text,
    validate_voice_design_inputs,
)


class Qwen3TTSAdapterTests(unittest.TestCase):
    def test_accepts_voice_design_input(self):
        validate_voice_design_inputs(
            "A low, calm, measured neutral voice with clear articulation.",
            "This is a short original reference line for the character.",
            "English",
        )

    def test_rejects_preview_outside_documented_bounds(self):
        with self.assertRaises(Qwen3TTSError):
            validate_voice_design_inputs("A calm voice.", "Too short.", "English")

    def test_rejects_empty_voice_description(self):
        with self.assertRaises(Qwen3TTSError):
            validate_voice_design_inputs("", "This is a sufficiently long preview line.", "English")

    def test_rejects_unsupported_language(self):
        with self.assertRaises(Qwen3TTSError):
            validate_segment_text("A sentence.", "Klingon")

    def test_accepts_bounded_segment(self):
        validate_segment_text("A sentence to narrate.", "English")

    def test_rejects_oversized_segment(self):
        with self.assertRaises(Qwen3TTSError):
            validate_segment_text("x" * (MAX_SEGMENT_CHARS + 1), "English")

    def test_adapter_import_does_not_load_gpu_dependencies(self):
        adapter = Qwen3TTSAdapter(device="cuda:0")
        self.assertEqual(adapter.device, "cuda:0")
        self.assertIsNone(adapter._torch)


if __name__ == "__main__":
    unittest.main()
