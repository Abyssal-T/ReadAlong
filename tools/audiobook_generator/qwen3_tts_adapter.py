"""Qwen3-TTS VoiceDesign -> Base reusable prompt -> segment synthesis adapter.

The imports are lazy so contract tests and CPU-only GitHub runners do not download or
initialize model weights. Actual inference requires a CUDA-capable worker with qwen-tts.
"""
from __future__ import annotations

from dataclasses import asdict
import importlib.util
from pathlib import Path
from typing import Any

VOICE_DESIGN_MODEL = "Qwen/Qwen3-TTS-12Hz-1.7B-VoiceDesign"
BASE_MODEL = "Qwen/Qwen3-TTS-12Hz-1.7B-Base"
MAX_SEGMENT_CHARS = 20_000
MAX_VOICE_DESCRIPTION_CHARS = 500
MIN_PREVIEW_CHARS = 15
MAX_PREVIEW_CHARS = 200
SUPPORTED_LANGUAGES = {"Chinese", "English", "Japanese", "Korean", "German", "French", "Russian", "Portuguese", "Spanish", "Italian"}


class Qwen3TTSError(RuntimeError):
    """Raised when Qwen3-TTS cannot load a model or produce a valid asset."""


def validate_voice_design_inputs(voice_description: str, preview_text: str, language: str) -> None:
    if not voice_description.strip() or len(voice_description) > MAX_VOICE_DESCRIPTION_CHARS:
        raise Qwen3TTSError("Voice description must contain 1–500 characters.")
    if not MIN_PREVIEW_CHARS <= len(preview_text.strip()) <= MAX_PREVIEW_CHARS:
        raise Qwen3TTSError("Synthetic reference text must contain 15–200 characters.")
    if language not in SUPPORTED_LANGUAGES:
        raise Qwen3TTSError("Unsupported Qwen3-TTS language.")


def validate_segment_text(text: str, language: str) -> None:
    if not text.strip() or len(text) > MAX_SEGMENT_CHARS:
        raise Qwen3TTSError("Speech segment must contain 1–20,000 characters.")
    if language not in SUPPORTED_LANGUAGES:
        raise Qwen3TTSError("Unsupported Qwen3-TTS language.")


class Qwen3TTSAdapter:
    def __init__(self, device: str = "cuda:0"):
        self.device = device
        self._torch = None
        self._soundfile = None
        self._model_class = None
        self._prompt_item_class = None

    def _load_runtime(self) -> None:
        if self._torch is not None:
            return
        try:
            import torch
            import soundfile
            from qwen_tts import Qwen3TTSModel
            from qwen_tts.inference.qwen3_tts_model import VoiceClonePromptItem
        except ImportError as exc:
            raise Qwen3TTSError("Install qwen-tts, PyTorch, and soundfile on the GPU worker.") from exc
        if not torch.cuda.is_available():
            raise Qwen3TTSError("Qwen3-TTS production inference requires a CUDA-capable worker.")
        self._torch = torch
        self._soundfile = soundfile
        self._model_class = Qwen3TTSModel
        self._prompt_item_class = VoiceClonePromptItem

    def _load_model(self, model_id: str):
        self._load_runtime()
        torch = self._torch
        dtype = torch.bfloat16 if torch.cuda.is_bf16_supported() else torch.float16
        attention = "flash_attention_2" if importlib.util.find_spec("flash_attn") else "sdpa"
        try:
            return self._model_class.from_pretrained(
                model_id,
                device_map=self.device,
                dtype=dtype,
                attn_implementation=attention,
            )
        except Exception as exc:
            raise Qwen3TTSError(f"Could not load Qwen3-TTS model {model_id}.") from exc

    def design_voice(
        self,
        voice_description: str,
        preview_text: str,
        language: str,
        reference_wav_path: str | Path,
        prompt_path: str | Path,
    ) -> dict[str, Any]:
        validate_voice_design_inputs(voice_description, preview_text, language)
        reference_path = Path(reference_wav_path)
        saved_prompt_path = Path(prompt_path)
        reference_path.parent.mkdir(parents=True, exist_ok=True)
        saved_prompt_path.parent.mkdir(parents=True, exist_ok=True)

        design_model = self._load_model(VOICE_DESIGN_MODEL)
        try:
            wavs, sample_rate = design_model.generate_voice_design(
                text=preview_text,
                language=language,
                instruct=voice_description,
            )
            if not wavs or sample_rate <= 0:
                raise Qwen3TTSError("VoiceDesign returned no valid reference audio.")
            self._soundfile.write(str(reference_path), wavs[0], sample_rate)
        except Qwen3TTSError:
            raise
        except Exception as exc:
            raise Qwen3TTSError("Qwen3-TTS VoiceDesign inference failed.") from exc
        finally:
            del design_model
            self._torch.cuda.empty_cache()

        base_model = self._load_model(BASE_MODEL)
        try:
            prompt_items = base_model.create_voice_clone_prompt(
                ref_audio=(wavs[0], sample_rate),
                ref_text=preview_text,
                x_vector_only_mode=False,
            )
            # Store only tensor/primitive dictionaries; load with weights_only=True later.
            serialized_items = []
            for item in prompt_items:
                item_data = asdict(item)
                for name, value in item_data.items():
                    if self._torch.is_tensor(value):
                        item_data[name] = value.detach().cpu()
                serialized_items.append(item_data)
            prompt_data = {
                "schema_version": 1,
                "model": BASE_MODEL,
                "items": serialized_items,
            }
            self._torch.save(prompt_data, saved_prompt_path)
        except Exception as exc:
            raise Qwen3TTSError("Could not create/save the reusable Qwen Base voice prompt.") from exc
        finally:
            del base_model
            self._torch.cuda.empty_cache()

        return {
            "reference_wav_path": str(reference_path),
            "prompt_path": str(saved_prompt_path),
            "sample_rate": int(sample_rate),
            "duration_seconds": len(wavs[0]) / float(sample_rate),
            "model": BASE_MODEL,
            "prompt_item_count": len(prompt_items),
        }

    def generate_segment(
        self,
        text: str,
        language: str,
        prompt_path: str | Path,
        output_wav_path: str | Path,
        seed: int | None = None,
    ) -> dict[str, Any]:
        validate_segment_text(text, language)
        prompt_file = Path(prompt_path)
        output_file = Path(output_wav_path)
        if not prompt_file.is_file():
            raise Qwen3TTSError("Reusable voice prompt file is missing.")
        output_file.parent.mkdir(parents=True, exist_ok=True)
        self._load_runtime()
        try:
            stored = self._torch.load(prompt_file, map_location="cpu", weights_only=True)
            if not isinstance(stored, dict) or stored.get("schema_version") != 1 or stored.get("model") != BASE_MODEL:
                raise Qwen3TTSError("Unsupported reusable voice prompt format.")
            items = stored.get("items")
            if not isinstance(items, list) or not items:
                raise Qwen3TTSError("Reusable voice prompt contains no prompt items.")
            prompt_items = [self._prompt_item_class(**item) for item in items]
        except Qwen3TTSError:
            raise
        except Exception as exc:
            raise Qwen3TTSError("Could not safely load the reusable voice prompt.") from exc

        model = self._load_model(BASE_MODEL)
        try:
            if seed is not None:
                self._torch.manual_seed(int(seed))
                self._torch.cuda.manual_seed_all(int(seed))
            wavs, sample_rate = model.generate_voice_clone(
                text=text,
                language=language,
                voice_clone_prompt=prompt_items,
            )
            if not wavs or sample_rate <= 0:
                raise Qwen3TTSError("Qwen Base returned no valid segment audio.")
            self._soundfile.write(str(output_file), wavs[0], sample_rate)
        except Qwen3TTSError:
            raise
        except Exception as exc:
            raise Qwen3TTSError("Qwen3-TTS Base segment generation failed.") from exc
        finally:
            del model
            self._torch.cuda.empty_cache()

        return {
            "audio_path": str(output_file),
            "sample_rate": int(sample_rate),
            "duration_seconds": len(wavs[0]) / float(sample_rate),
            "bytes": output_file.stat().st_size,
            "model": BASE_MODEL,
        }
