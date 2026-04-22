#!/usr/bin/env python3
"""
Extract tables from a PDF using Microsoft Table Transformer (TATR).
Two-stage: table detection, then structure recognition (rows+cols).
Cell text is pulled from the PDF's native text layer using pymupdf.

Usage: python tatr_extract.py <pdf_path> <output_json>
"""
import json
import os
import sys

# Cache HuggingFace model weights inside the project folder (not the user home)
# so they stay with the app and don't re-download on different machines.
_SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
_PROJECT_ROOT = os.path.dirname(_SCRIPT_DIR)
_MODEL_CACHE = os.path.join(_PROJECT_ROOT, "models")
os.makedirs(_MODEL_CACHE, exist_ok=True)
os.environ["HF_HOME"] = _MODEL_CACHE
os.environ["TRANSFORMERS_CACHE"] = _MODEL_CACHE
os.environ["HUGGINGFACE_HUB_CACHE"] = _MODEL_CACHE

try:
    import torch
    import fitz  # pymupdf
    from PIL import Image
    from transformers import AutoImageProcessor, TableTransformerForObjectDetection
except ImportError as e:
    print(json.dumps({"error": f"Missing dep: {e}. Run: pip install torch transformers timm pymupdf pillow"}),
          file=sys.stderr)
    sys.exit(2)


DEVICE = "cuda" if torch.cuda.is_available() else "cpu"
DET_MODEL_ID = "microsoft/table-transformer-detection"
STRUCT_MODEL_ID = "microsoft/table-transformer-structure-recognition-v1.1-all"

_det_proc = None
_det_model = None
_struct_proc = None
_struct_model = None


def _fix_processor_size(proc):
    """TATR's preprocessor_config.json only has 'longest_edge' but newer transformers
    requires both 'shortest_edge' and 'longest_edge'. Patch it."""
    size = getattr(proc, "size", None)
    if isinstance(size, dict):
        if "shortest_edge" not in size:
            size["shortest_edge"] = 800
        if "longest_edge" not in size:
            size["longest_edge"] = 1333
        proc.size = size


def load_models():
    global _det_proc, _det_model, _struct_proc, _struct_model
    if _det_model is None:
        print("Loading table-transformer-detection…", file=sys.stderr)
        _det_proc = AutoImageProcessor.from_pretrained(DET_MODEL_ID)
        _fix_processor_size(_det_proc)
        _det_model = TableTransformerForObjectDetection.from_pretrained(DET_MODEL_ID).to(DEVICE).eval()
        print("Loading table-transformer-structure-recognition…", file=sys.stderr)
        _struct_proc = AutoImageProcessor.from_pretrained(STRUCT_MODEL_ID)
        _fix_processor_size(_struct_proc)
        _struct_model = TableTransformerForObjectDetection.from_pretrained(STRUCT_MODEL_ID).to(DEVICE).eval()


def detect_tables(pil_image, threshold=0.7):
    inputs = _det_proc(pil_image, return_tensors="pt").to(DEVICE)
    with torch.no_grad():
        outputs = _det_model(**inputs)
    target = torch.tensor([pil_image.size[::-1]])  # (H, W)
    results = _det_proc.post_process_object_detection(outputs, target_sizes=target, threshold=threshold)[0]
    boxes = []
    for score, label, box in zip(results["scores"], results["labels"], results["boxes"]):
        cls = _det_model.config.id2label[label.item()]
        if cls == "table":
            boxes.append(box.tolist())
    return boxes


def recognize_structure(table_image, threshold=0.6):
    inputs = _struct_proc(table_image, return_tensors="pt").to(DEVICE)
    with torch.no_grad():
        outputs = _struct_model(**inputs)
    target = torch.tensor([table_image.size[::-1]])
    results = _struct_proc.post_process_object_detection(outputs, target_sizes=target, threshold=threshold)[0]
    rows, cols = [], []
    for score, label, box in zip(results["scores"], results["labels"], results["boxes"]):
        cls = _struct_model.config.id2label[label.item()]
        b = box.tolist()
        if cls == "table row":
            rows.append(b)
        elif cls == "table column":
            cols.append(b)
    rows.sort(key=lambda r: r[1])
    cols.sort(key=lambda c: c[0])
    return rows, cols


def process_pdf(pdf_path):
    load_models()
    doc = fitz.open(pdf_path)
    all_tables = []
    dpi = 144
    img_to_pdf = 72.0 / dpi
    for page_idx, page in enumerate(doc):
        pix = page.get_pixmap(dpi=dpi)
        img = Image.frombytes("RGB", (pix.width, pix.height), pix.samples)
        table_boxes = detect_tables(img)
        for tbox in table_boxes:
            tx1, ty1, tx2, ty2 = tbox
            pad = 10
            cx1i, cy1i = max(0, tx1 - pad), max(0, ty1 - pad)
            cx2i, cy2i = min(img.width, tx2 + pad), min(img.height, ty2 + pad)
            crop = img.crop((cx1i, cy1i, cx2i, cy2i))
            rows, cols = recognize_structure(crop)
            if not rows or not cols:
                continue
            grid = []
            for r in rows:
                row_cells = []
                for c in cols:
                    ax1 = max(r[0], c[0])
                    ay1 = max(r[1], c[1])
                    ax2 = min(r[2], c[2])
                    ay2 = min(r[3], c[3])
                    if ax2 <= ax1 or ay2 <= ay1:
                        row_cells.append("")
                        continue
                    # cell bbox in full-page image coords
                    ix1, iy1 = ax1 + cx1i, ay1 + cy1i
                    ix2, iy2 = ax2 + cx1i, ay2 + cy1i
                    # convert to PDF points
                    pdf_rect = fitz.Rect(ix1 * img_to_pdf, iy1 * img_to_pdf,
                                         ix2 * img_to_pdf, iy2 * img_to_pdf)
                    text = page.get_textbox(pdf_rect).strip().replace("\n", " ")
                    row_cells.append(text)
                grid.append(row_cells)
            # drop fully empty rows
            grid = [r for r in grid if any(c.strip() for c in r)]
            if grid:
                all_tables.append({"page": page_idx + 1, "rows": grid})
    return all_tables


def main():
    if len(sys.argv) < 3:
        print("Usage: tatr_extract.py <pdf_path> <output_json>", file=sys.stderr)
        sys.exit(1)
    pdf_path, out_path = sys.argv[1], sys.argv[2]
    result = {"pages": 0, "tables": []}
    try:
        with fitz.open(pdf_path) as d:
            result["pages"] = len(d)
        result["tables"] = process_pdf(pdf_path)
    except Exception as e:
        result["error"] = f"{type(e).__name__}: {e}"
    with open(out_path, "w", encoding="utf-8") as f:
        json.dump(result, f, ensure_ascii=False)


if __name__ == "__main__":
    main()
