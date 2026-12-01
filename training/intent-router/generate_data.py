"""Regenerate `data/paraphrases.json` and `data/hard.json`.

This is how the shipped training data was produced: a language model asked for sentences a person
would actually say, in two batches — one ordinary and varied, one deliberately colloquial and
indirect. Running it again gives a different sample, which is useful when adding an intent, and
destructive when you only meant to retrain, so the generated files are committed and `train.py`
never calls this.

Needs an Ollama daemon with a capable model. Point `OLLAMA_MODEL` at one you have.

    python3 generate_data.py            # writes data/*.json
"""

from __future__ import annotations

import json
import os
import urllib.request
from pathlib import Path

MODEL = os.environ.get("OLLAMA_MODEL", "glm-5.3-flash:cloud")
API = os.environ.get("OLLAMA_HOST", "http://127.0.0.1:11434") + "/api/chat"
DATA = Path(__file__).parent / "data"

INTENTS = {
    "time": "ask what time it is right now",
    "date": "ask what today's date is, or what day of the week it is",
    "timer": "ask to set a countdown timer for some duration",
    "other": (
        "ask for something a small voice assistant cannot do: weather, music, phone calls, "
        "messages, jokes, news, navigation, shopping"
    ),
}

BATCHES = {
    "paraphrases.json": (
        30,
        "Vary phrasing a lot: questions, commands, casual, formal, indirect, polite and blunt. "
        "No duplicates.",
    ),
    "hard.json": (
        12,
        "Make them unusual, indirect or colloquial, the way real people mumble requests. "
        "No duplicates.",
    ),
}


def ask(prompt: str) -> str:
    body = json.dumps(
        {
            "model": MODEL,
            "messages": [{"role": "user", "content": prompt}],
            "stream": False,
            "options": {"temperature": 0.9},
        }
    ).encode()
    request = urllib.request.Request(API, data=body, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(request, timeout=180) as response:
        return json.load(response)["message"]["content"]


def main() -> None:
    for filename, (count, style) in BATCHES.items():
        payload = {}
        for language, language_name in (("en", "English"), ("zh", "Simplified Chinese")):
            for intent, description in INTENTS.items():
                prompt = (
                    f"Write {count} short {language_name} utterances a person might say to a voice "
                    f"assistant to {description}. {style} Reply with a JSON array of strings only, "
                    f"no commentary."
                )
                text = ask(prompt)
                start, end = text.find("["), text.rfind("]")
                payload[f"{language}:{intent}"] = json.loads(text[start : end + 1]) if start >= 0 else []
                print(f"{filename} {language}:{intent} -> {len(payload[f'{language}:{intent}'])}")
        (DATA / filename).write_text(json.dumps(payload, ensure_ascii=False, indent=1))


if __name__ == "__main__":
    main()
