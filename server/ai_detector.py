import logging
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Dict, List, Optional

import cv2
import numpy as np

log = logging.getLogger("mctv.ai")

MODELS_DIR = Path(__file__).parent / "models"
ONNX_PATH = MODELS_DIR / "yolov5n.onnx"
HAND_TASK_PATH = MODELS_DIR / "hand_landmarker.task"
CLF_TASK_PATH = MODELS_DIR / "efficientnet_lite0.tflite"

COCO_CLASSES = [
    "person", "bicycle", "car", "motorcycle", "airplane", "bus", "train", "truck", "boat",
    "traffic light", "fire hydrant", "stop sign", "parking meter", "bench", "bird", "cat",
    "dog", "horse", "sheep", "cow", "elephant", "bear", "zebra", "giraffe", "backpack",
    "umbrella", "handbag", "tie", "suitcase", "frisbee", "skis", "snowboard", "sports ball",
    "kite", "baseball bat", "baseball glove", "skateboard", "surfboard", "tennis racket",
    "bottle", "wine glass", "cup", "fork", "knife", "spoon", "bowl", "banana", "apple",
    "sandwich", "orange", "broccoli", "carrot", "hot dog", "pizza", "donut", "cake",
    "chair", "couch", "potted plant", "bed", "dining table", "toilet", "tv", "laptop",
    "mouse", "remote", "keyboard", "cell phone", "microwave", "oven", "toaster", "sink",
    "refrigerator", "book", "clock", "vase", "scissors", "teddy bear", "hair drier", "toothbrush",
]

MAJOR_CLASSES = {
    "person", "hand", "bicycle", "car", "motorcycle", "bus", "train", "truck", "boat",
    "cat", "dog", "horse", "bear", "backpack", "handbag", "suitcase",
    "cell phone", "laptop", "keyboard", "mouse", "remote", "bottle", "cup",
    "book", "scissors", "knife", "clock", "umbrella",
}

IGNORED_SCENE_LABELS = {
    "window shade", "window screen", "curtain", "theater curtain", "studio couch",
    "sliding door", "wardrobe", "bookcase", "wall clock", "spotlight", "lampshade",
    "monitor", "screen", "television", "home theater", "desktop computer",
}


@dataclass
class DetectionResult:
    detections: List[Dict[str, Any]] = field(default_factory=list)
    motion_pct: float = 0.0
    major_instance: bool = False
    summary: str = ""
    annotated_jpeg: Optional[bytes] = None


class SmartDetector:
    """Runs YOLOv5n ONNX + MediaPipe HandLandmarker + EfficientNet ImageClassifier + motion detection."""

    def __init__(self, confidence_threshold: float = 0.30, motion_threshold_pct: float = 4.0):
        self.confidence_threshold = confidence_threshold
        self.motion_threshold_pct = motion_threshold_pct
        self.prev_gray: Dict[str, np.ndarray] = {}
        self.last_infer_ts: Dict[str, float] = {}
        self.last_detections: Dict[str, List[Dict[str, Any]]] = {}
        self.last_scene_tags: Dict[str, List[str]] = {}

        if ONNX_PATH.exists():
            self.net = cv2.dnn.readNetFromONNX(str(ONNX_PATH))
            log.info("Loaded YOLOv5n ONNX object detection model")
        else:
            self.net = None
            log.warning("YOLOv5n model not found at %s", ONNX_PATH)

        self.hand_landmarker = None
        self.image_classifier = None
        self.mp = None
        try:
            import mediapipe as mp
            from mediapipe.tasks.python import vision

            self.mp = mp
            if HAND_TASK_PATH.exists():
                base_h = mp.tasks.BaseOptions(model_asset_path=str(HAND_TASK_PATH))
                self.hand_landmarker = vision.HandLandmarker.create_from_options(
                    vision.HandLandmarkerOptions(
                        base_options=base_h,
                        num_hands=4,
                        min_hand_detection_confidence=0.35,
                        min_hand_presence_confidence=0.35,
                    )
                )
                log.info("Loaded MediaPipe HandLandmarker")

            if CLF_TASK_PATH.exists():
                base_c = mp.tasks.BaseOptions(model_asset_path=str(CLF_TASK_PATH))
                self.image_classifier = vision.ImageClassifier.create_from_options(
                    vision.ImageClassifierOptions(
                        base_options=base_c,
                        max_results=3,
                        score_threshold=0.25,
                    )
                )
                log.info("Loaded MediaPipe EfficientNet ImageClassifier (1000 everyday classes)")
        except Exception as e:
            log.warning("MediaPipe optional detectors unavailable: %s", e)

    def clear_device(self, device_id: str) -> None:
        self.prev_gray.pop(device_id, None)
        self.last_infer_ts.pop(device_id, None)
        self.last_detections.pop(device_id, None)
        self.last_scene_tags.pop(device_id, None)

    def _run_yolo(self, frame: np.ndarray) -> List[Dict[str, Any]]:
        h, w = frame.shape[:2]
        blob = cv2.dnn.blobFromImage(frame, 1.0 / 255.0, (640, 640), swapRB=True, crop=False)
        self.net.setInput(blob)
        preds = self.net.forward()[0]

        obj_confs = preds[:, 4]
        mask = obj_confs >= self.confidence_threshold
        filtered = preds[mask]
        if len(filtered) == 0:
            return []

        class_scores = filtered[:, 5:]
        class_ids = np.argmax(class_scores, axis=1)
        class_confs = class_scores[np.arange(len(filtered)), class_ids]
        scores = filtered[:, 4] * class_confs

        keep = scores >= self.confidence_threshold
        filtered = filtered[keep]
        class_ids = class_ids[keep]
        scores = scores[keep]
        if len(filtered) == 0:
            return []

        sx = w / 640.0
        sy = h / 640.0
        boxes, conf_list, cls_list = [], [], []
        for row, cid, sc in zip(filtered, class_ids, scores):
            cx, cy, bw, bh = row[0] * sx, row[1] * sy, row[2] * sx, row[3] * sy
            x1 = max(0, int(cx - bw / 2))
            y1 = max(0, int(cy - bh / 2))
            boxes.append([x1, y1, int(bw), int(bh)])
            conf_list.append(float(sc))
            cls_list.append(int(cid))

        indices = cv2.dnn.NMSBoxes(boxes, conf_list, self.confidence_threshold, 0.45)
        dets: List[Dict[str, Any]] = []
        if len(indices) > 0:
            for idx in np.array(indices).flatten():
                x, y, bw, bh = boxes[idx]
                cid = cls_list[idx]
                label = COCO_CLASSES[cid] if 0 <= cid < len(COCO_CLASSES) else f"class_{cid}"
                dets.append({
                    "label": label,
                    "confidence": round(conf_list[idx] * 100, 1),
                    "box": [x, y, min(w - 1, x + bw), min(h - 1, y + bh)],
                })
        return dets

    def _run_mediapipe(self, frame: np.ndarray, dets: List[Dict[str, Any]]) -> List[str]:
        if self.mp is None:
            return []
        h, w = frame.shape[:2]
        rgb = cv2.cvtColor(frame, cv2.COLOR_BGR2RGB)
        mp_img = self.mp.Image(image_format=self.mp.ImageFormat.SRGB, data=rgb)

        # 1. Hand detection
        if self.hand_landmarker is not None:
            try:
                res = self.hand_landmarker.detect(mp_img)
                for idx, lm_list in enumerate(res.hand_landmarks or []):
                    xs = [int(lm.x * w) for lm in lm_list]
                    ys = [int(lm.y * h) for lm in lm_list]
                    x1 = max(0, min(xs) - 12)
                    y1 = max(0, min(ys) - 12)
                    x2 = min(w - 1, max(xs) + 12)
                    y2 = min(h - 1, max(ys) + 12)
                    score = 90.0
                    if res.handedness and idx < len(res.handedness) and res.handedness[idx]:
                        score = round(res.handedness[idx][0].score * 100, 1)
                    dets.append({"label": "hand", "confidence": score, "box": [x1, y1, x2, y2]})
            except Exception:
                pass

        # 2. Everyday object classification (headphones, glasses, watch, mug, etc.)
        scene_tags: List[str] = []
        if self.image_classifier is not None:
            try:
                # Classify center crop where held/placed objects usually appear
                ch1, ch2 = int(h * 0.15), int(h * 0.85)
                cw1, cw2 = int(w * 0.15), int(w * 0.85)
                crop_rgb = np.ascontiguousarray(rgb[ch1:ch2, cw1:cw2])
                crop_img = self.mp.Image(image_format=self.mp.ImageFormat.SRGB, data=crop_rgb)
                cres = self.image_classifier.classify(crop_img)
                if cres.classifications:
                    for cat in cres.classifications[0].categories:
                        cname = (cat.category_name or "").lower().strip()
                        if cname and cname not in IGNORED_SCENE_LABELS and cat.score >= 0.25:
                            scene_tags.append(f"{cname} ({int(cat.score * 100)}%)")
            except Exception:
                pass
        return scene_tags[:2]

    def analyze(self, device_id: str, jpeg_bytes: bytes) -> DetectionResult:
        arr = np.frombuffer(jpeg_bytes, dtype=np.uint8)
        frame = cv2.imdecode(arr, cv2.IMREAD_COLOR)
        if frame is None:
            return DetectionResult(annotated_jpeg=jpeg_bytes)

        h, w = frame.shape[:2]

        # 1. Movement / Motion detection
        small = cv2.resize(frame, (320, 180))
        gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY)
        gray = cv2.GaussianBlur(gray, (15, 15), 0)

        motion_pct = 0.0
        prev = self.prev_gray.get(device_id)
        if prev is not None and prev.shape == gray.shape:
            diff = cv2.absdiff(prev, gray)
            _, thresh = cv2.threshold(diff, 25, 255, cv2.THRESH_BINARY)
            changed = int(np.count_nonzero(thresh))
            motion_pct = round((changed / thresh.size) * 100.0, 2)
        self.prev_gray[device_id] = gray

        # 2. ML Object + Hand + Everyday Classifier (throttled to ~2.5 Hz per camera)
        now = time.time()
        detections = self.last_detections.get(device_id, [])
        scene_tags = self.last_scene_tags.get(device_id, [])
        if (now - self.last_infer_ts.get(device_id, 0.0)) >= 0.40:
            self.last_infer_ts[device_id] = now
            new_dets = self._run_yolo(frame) if self.net is not None else []
            scene_tags = self._run_mediapipe(frame, new_dets)
            detections = new_dets
            self.last_detections[device_id] = detections
            self.last_scene_tags[device_id] = scene_tags

        # 3. Determine major instance
        major_objs = [d for d in detections if d["label"] in MAJOR_CLASSES]
        major_motion = motion_pct >= self.motion_threshold_pct
        major_instance = bool(major_objs) or bool(scene_tags) or major_motion

        parts: List[str] = []
        if major_objs:
            top = sorted(major_objs, key=lambda x: x["confidence"], reverse=True)[:3]
            parts.extend(f"{d['label']} ({int(d['confidence'])}%)" for d in top)
        if scene_tags:
            parts.extend(scene_tags)
        if major_motion:
            parts.append(f"Motion {motion_pct:.1f}%")
        summary = ", ".join(parts)

        # 4. Annotate frame with bounding boxes & AI status
        annotated = frame.copy()
        for d in detections:
            x1, y1, x2, y2 = d["box"]
            if d["label"] == "hand":
                color = (16, 185, 129)  # Green for hand (BGR)
            elif d["label"] in MAJOR_CLASSES:
                color = (68, 68, 239)   # Red for major objects
            else:
                color = (246, 130, 59)  # Blue for other objects
            cv2.rectangle(annotated, (x1, y1), (x2, y2), color, 2)
            txt = f"{d['label']} {int(d['confidence'])}%"
            cv2.putText(annotated, txt, (x1, max(18, y1 - 6)), cv2.FONT_HERSHEY_SIMPLEX, 0.55, color, 2)

        if scene_tags:
            cv2.putText(annotated, "Object: " + ", ".join(scene_tags), (12, 26), cv2.FONT_HERSHEY_SIMPLEX, 0.58, (110, 231, 183), 2)

        if major_motion:
            cv2.putText(annotated, f"MOTION {motion_pct:.1f}%", (12, h - 14), cv2.FONT_HERSHEY_SIMPLEX, 0.6, (0, 191, 255), 2)

        ok, enc = cv2.imencode(".jpg", annotated, [int(cv2.IMWRITE_JPEG_QUALITY), 70])
        return DetectionResult(
            detections=detections,
            motion_pct=motion_pct,
            major_instance=major_instance,
            summary=summary,
            annotated_jpeg=enc.tobytes() if ok else jpeg_bytes,
        )
