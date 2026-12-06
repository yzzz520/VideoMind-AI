# Third-Party Notices

## VideoLingo

The subtitle pipeline architecture and several reliability patterns in this directory were
inspired by [Huanshere/VideoLingo](https://github.com/Huanshere/VideoLingo), which is licensed
under the Apache License 2.0.

Patterns adapted include:

- multi-probe language detection and script validation;
- intermediate-file based pipeline stages;
- content-addressed ASR caching;
- video-level summary and terminology extraction before translation.

VideoMind's implementation is integrated with its own Spring Boot task system, Ollama models,
subtitle data contract, and review workflow. It does not include VideoLingo's Streamlit UI,
TTS stack, or dubbing pipeline.

## Qwen3-ASR and Qwen3-ForcedAligner

The unified multilingual speech-recognition and timestamp-alignment route uses
Qwen3-ASR-0.6B and Qwen3-ForcedAligner-0.6B through the `qwen-asr` package.
The model cards for these releases declare the Apache License 2.0.

## faster-whisper

The project uses faster-whisper's bundled Silero VAD utilities for speech-region detection.
The Whisper model itself is not loaded during the Qwen3-ASR route.
