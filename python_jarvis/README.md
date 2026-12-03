# Jarvis — 4-Stage Low-Latency Voice Assistant (Python)

A modular, offline-first wake-word voice assistant built in Python implementing a continuous 4-stage pipeline:

1. **Audio Capture (Continuous Background Listening):** Captures 16 kHz mono PCM frames locally via `sounddevice` with ambient noise calibration and zero external network traffic.
2. **Analysis (Wake-Word Detection):** Scans incoming local audio frames continuously using an offline wake-word engine (`openWakeWord` `"hey_jarvis"` by default, or Picovoice `Porcupine`) while ignoring ambient noise and unrelated speech.
3. **Activation (Conversation & Command Mode):** Plays a synthesized confirmation chime (or `"Yes, sir?"`), captures the spoken command with adaptive VAD endpointing, transcribes locally (`faster-whisper` or `SpeechRecognition`), resolves intent via Gemini or OpenAI with strict timeouts, and responds via TTS (`pyttsx3` or `edge-tts`).
4. **Return to Listen (State Reset):** Immediately resets the active conversation stream once TTS finishes—or after **5 seconds of user silence**—and loops cleanly back to Stage 1 without restarting.

## Step-by-Step Setup Instructions

1. **Create and activate a Python 3.10+ virtual environment**
   ```bash
   cd python_jarvis
   python3 -m venv .venv
   source .venv/bin/activate        # macOS / Linux
   # .venv\Scripts\activate         # Windows PowerShell
   ```

2. **Install system audio dependency (Linux only)**
   ```bash
   sudo apt-get update && sudo apt-get install -y portaudio19-dev espeak-ng ffmpeg
   ```
   *(macOS ships CoreAudio natively; Windows ships WASAPI natively.)*

3. **Install Python dependencies**
   ```bash
   pip install --upgrade pip
   pip install -r requirements.txt
   ```

4. **Configure API keys**
   ```bash
   cp .env.example .env
   ```
   Edit `.env` and set `GEMINI_API_KEY` (or `OPENAI_API_KEY` with `JARVIS_LLM_PROVIDER=openai`). Stages 1 and 2 remain 100% local and offline.

5. **Run Jarvis**
   ```bash
   python main.py
   ```
   Optional flags:
   ```bash
   python main.py --wake-engine openwakeword --provider gemini --stt faster_whisper --tts pyttsx3
   ```

6. **Run Unit Tests (No Microphone Required)**
   ```bash
   python3 -m unittest discover -s tests -v
   ```
