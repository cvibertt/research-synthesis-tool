#!/usr/bin/env python3
"""
Extract underlying data from a chart image using Google DePlot.
Input is an image file (any format PIL can open). Output is JSON with
the pipe-delimited table DePlot produces, plus parsed rows for display.

Usage: python deplot_extract.py <image_path> <output_json>
"""
import json
import os
import sys

# Cache HuggingFace model weights in the project-local models/ folder
_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
_PROJECT_ROOT = os.path.dirname(_SCRIPT_DIR)
_MODEL_CACHE = os.path.join(_PROJECT_ROOT, "models")
os.makedirs(_MODEL_CACHE, exist_ok=True)
os.environ["HF_HOME"] = _MODEL_CACHE
os.environ["TRANSFORMERS_CACHE"] = _MODEL_CACHE
os.environ["HUGGINGFACE_HUB_CACHE"] = _MODEL_CACHE

try:
    import torch
    from PIL import Image
    from transformers import Pix2StructProcessor, Pix2StructForConditionalGeneration
except ImportError as e:
    print(json.dumps({"error": f"Missing dep: {e}. Run: pip install torch transformers pillow"}),
          file=sys.stderr)
    sys.exit(2)


DEVICE = "cuda" if torch.cuda.is_available() else "cpu"
MODEL_ID = "google/deplot"


def parse_deplot_output(raw: str):
    """DePlot returns pipe-delimited rows. First tokens may be metadata (TITLE, etc.)."""
    lines = [ln.strip() for ln in raw.splitlines() if ln.strip()]
    title = ""
    rows = []
    for ln in lines:
        parts = [p.strip() for p in ln.split("|")]
        if len(parts) == 0:
            continue
        if parts[0].upper() in ("TITLE", "CHART TITLE"):
            if len(parts) >= 2:
                title = parts[1]
            continue
        rows.append(parts)
    return {"title": title, "rows": rows}


def main():
    if len(sys.argv) < 3:
        print("Usage: deplot_extract.py <image_path> <output_json>", file=sys.stderr)
        sys.exit(1)
    img_path, out_path = sys.argv[1], sys.argv[2]
    result = {"raw": "", "title": "", "rows": []}
    try:
        print("Loading DePlot (google/deplot)…", file=sys.stderr)
        processor = Pix2StructProcessor.from_pretrained(MODEL_ID)
        model = Pix2StructForConditionalGeneration.from_pretrained(MODEL_ID).to(DEVICE).eval()

        image = Image.open(img_path).convert("RGB")
        prompt = "Generate underlying data table of the figure below:"
        inputs = processor(images=image, text=prompt, return_tensors="pt").to(DEVICE)
        with torch.no_grad():
            predictions = model.generate(**inputs, max_new_tokens=1024)
        raw = processor.decode(predictions[0], skip_special_tokens=True)
        result["raw"] = raw
        parsed = parse_deplot_output(raw)
        result["title"] = parsed["title"]
        result["rows"] = parsed["rows"]
    except Exception as e:
        result["error"] = f"{type(e).__name__}: {e}"

    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False)


if __name__ == "__main__":
    main()
