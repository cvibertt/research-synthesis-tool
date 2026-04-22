#!/usr/bin/env python3
"""
Pre-download all HuggingFace models into the project-local models/ folder.
Run once to avoid first-use delays during extraction.
Usage: python download_models.py
"""
import os
import sys

_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
_PROJECT_ROOT = os.path.dirname(_SCRIPT_DIR)
_MODEL_CACHE = os.path.join(_PROJECT_ROOT, "models")
os.makedirs(_MODEL_CACHE, exist_ok=True)
os.environ["HF_HOME"] = _MODEL_CACHE
os.environ["TRANSFORMERS_CACHE"] = _MODEL_CACHE
os.environ["HUGGINGFACE_HUB_CACHE"] = _MODEL_CACHE

print(f"Cache directory: {_MODEL_CACHE}\n")

import io
# Force UTF-8 output so non-ASCII chars work on Windows cp1252 consoles
sys.stdout = io.TextIOWrapper(sys.stdout.buffer, encoding="utf-8", errors="replace")
sys.stderr = io.TextIOWrapper(sys.stderr.buffer, encoding="utf-8", errors="replace")

MODELS = [
    ("google/deplot", "Pix2Struct (chart-to-data)"),
    ("microsoft/table-transformer-detection", "TATR - table detection"),
    ("microsoft/table-transformer-structure-recognition-v1.1-all", "TATR - structure recognition"),
]

try:
    from huggingface_hub import snapshot_download
except ImportError:
    print("Installing huggingface_hub…")
    import subprocess
    subprocess.check_call([sys.executable, "-m", "pip", "install", "huggingface_hub"])
    from huggingface_hub import snapshot_download

for model_id, desc in MODELS:
    print(f"=== {desc} ({model_id}) ===")
    try:
        path = snapshot_download(repo_id=model_id, cache_dir=_MODEL_CACHE)
        print(f"  ✓ Downloaded to {path}\n")
    except Exception as e:
        print(f"  ✗ Failed: {e}\n")

print("Done. All models cached in " + _MODEL_CACHE)
