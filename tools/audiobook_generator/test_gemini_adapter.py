import json
import unittest
from unittest.mock import patch

from gemini_adapter import (
    GeminiAnalysisError,
    GeminiChapterAnalyzer,
    validate_analysis,
)


class FakeResponse:
    def __init__(self, body):
        self.body = body

    def __enter__(self):
        return self

    def __exit__(self, *_args):
        return False

    def read(self, _limit):
        return self.body


def interaction_for(result, status="completed"):
    return json.dumps({
        "status": status,
        "steps": [{
            "type": "model_output",
            "content": [{"type": "text", "text": json.dumps(result)}],
        }],
    }).encode("utf-8")


class GeminiAdapterTests(unittest.TestCase):
    def setUp(self):
        self.result = {
            "chapter_id": "chapter-1",
            "entities": [{
                "mention_text": "Mira",
                "canonical_name": "Mira",
                "is_character": True,
                "is_possible_speaker": True,
                "gender_presentation": "unknown",
                "description_evidence": "Named in the excerpt.",
                "voice_notes": "",
                "confidence": 0.8,
            }],
            "dialogue": [{
                "quote": "Stay behind me.",
                "speaker_name": "Mira",
                "matched_speaker_id": "cast-mira",
                "attribution_evidence": "The preceding dialogue tag names Mira.",
                "confidence": 0.95,
            }],
            "unresolved_references": [],
        }

    @patch("gemini_adapter.urlopen")
    def test_uses_non_stored_structured_interactions_request(self, mocked_urlopen):
        mocked_urlopen.return_value = FakeResponse(interaction_for(self.result))
        analyzer = GeminiChapterAnalyzer(api_key="test-key")
        result = analyzer.analyze_chunk(
            "chapter-1", "First chapter", "Mira said, 'Stay behind me.'",
            [{"speaker_id": "cast-mira", "canonical_name": "Mira"}],
        )
        self.assertEqual({key: value for key, value in result.items() if key != "provenance"}, self.result)
        self.assertEqual(result["provenance"]["provider"], "Gemini")
        self.assertEqual(result["provenance"]["model"], "gemini-3.8-flash")
        self.assertFalse(result["provenance"]["store"])
        request = mocked_urlopen.call_args.args[0]
        body = json.loads(request.data)
        self.assertFalse(body["store"])
        self.assertEqual(body["model"], "gemini-3.8-flash")
        self.assertEqual(body["response_format"]["mime_type"], "application/json")
        self.assertIn("Mira said", body["input"])
        self.assertIn("one dialogue record for every individual utterance occurrence", body["input"])
        self.assertIn("preserve source order", body["input"])
        self.assertEqual(request.get_header("X-goog-api-key"), "test-key")

    def test_rejects_entity_mention_not_present_in_source(self):
        result = json.loads(json.dumps(self.result))
        result["entities"][0]["mention_text"] = "Zorath"
        with self.assertRaises(GeminiAnalysisError):
            validate_analysis(result, "chapter-1", {"cast-mira"}, "Mira said stay behind me.")

    def test_rejects_dialogue_quote_not_present_in_source(self):
        result = json.loads(json.dumps(self.result))
        result["dialogue"][0]["quote"] = "I will destroy the world."
        with self.assertRaises(GeminiAnalysisError):
            validate_analysis(result, "chapter-1", {"cast-mira"}, "Mira said, 'Stay behind me.'")

    def test_rejects_reusing_single_source_occurrence_as_two_utterances(self):
        result = json.loads(json.dumps(self.result))
        result["dialogue"] = [dict(result["dialogue"][0]), dict(result["dialogue"][0])]
        with self.assertRaises(GeminiAnalysisError):
            validate_analysis(result, "chapter-1", {"cast-mira"}, "Mira said, 'Stay behind me.'")

    def test_accepts_repeated_identical_utterances_in_source_order(self):
        result = json.loads(json.dumps(self.result))
        result["dialogue"] = [dict(result["dialogue"][0]), dict(result["dialogue"][0])]
        validate_analysis(result, "chapter-1", {"cast-mira"}, "Mira said, 'Stay behind me.' Then Mira repeated, 'Stay behind me.'")

    @patch("gemini_adapter.urlopen")
    def test_rejects_cast_id_not_in_known_cast(self, mocked_urlopen):
        result = json.loads(json.dumps(self.result))
        result["dialogue"][0]["matched_speaker_id"] = "invented-id"
        mocked_urlopen.return_value = FakeResponse(interaction_for(result))
        analyzer = GeminiChapterAnalyzer(api_key="test-key")
        with self.assertRaises(GeminiAnalysisError):
            analyzer.analyze_chunk(
                "chapter-1", "First chapter", "Mira said, 'Stay behind me.'",
                [{"speaker_id": "cast-mira", "canonical_name": "Mira"}],
            )

    @patch("gemini_adapter.urlopen")
    def test_rejects_non_completed_interaction(self, mocked_urlopen):
        mocked_urlopen.return_value = FakeResponse(interaction_for(self.result, "in_progress"))
        analyzer = GeminiChapterAnalyzer(api_key="test-key")
        with self.assertRaises(GeminiAnalysisError):
            analyzer.analyze_chunk("chapter-1", "First chapter", "Short excerpt.")

    def test_requires_api_key(self):
        with patch.dict("os.environ", {}, clear=True):
            with self.assertRaises(GeminiAnalysisError):
                GeminiChapterAnalyzer(api_key="")

    def test_rejects_oversized_excerpt_before_network(self):
        analyzer = GeminiChapterAnalyzer(api_key="test-key")
        with self.assertRaises(GeminiAnalysisError):
            analyzer.analyze_chunk("chapter-1", "Title", "x" * 60_001)


if __name__ == "__main__":
    unittest.main()
