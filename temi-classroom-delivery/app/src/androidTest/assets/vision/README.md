`pose.jpg` is the MediaPipe project's public vision test fixture:
https://storage.googleapis.com/mediapipe-assets/pose.jpg

Fixture inventory: https://github.com/google-ai-edge/mediapipe/blob/master/mediapipe/tasks/testdata/vision/BUILD

Used only in the Android test APK, not the delivery app. Tests exercise actual
EfficientDet inference on a visible person, a blank frame, and a two-person composite.
They do not send navigation commands or establish a real-world detection distance.
