# Person detection model

- Model: Google MediaPipe EfficientDet-Lite0, int8, model version 1 (COCO labels).
- Source: https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite0/int8/1/efficientdet_lite0.tflite
- Documentation: https://developers.google.com/edge/mediapipe/solutions/vision/object_detector
- SHA-256: `0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb`
- Runtime: MediaPipe Tasks Vision 0.10.32, CPU; packaged with the APK for offline inference.
- Only the `person` category, score >= 0.55, maximum 10 detections.

Detections give image rectangles, not measured depth or person identities. The app does not
store or transmit camera frames. Its optional short approach requires independent, fresh
temi distance readings for a single centered person; detection alone never authorizes motion.
