package com.androidcameramcp.agent.vision.ml

/** How capable a phone is for on-device models. Only a recommendation; users can enable anything. */
enum class Tier(val label: String) { BASIC("basic"), STANDARD("standard"), HIGH("high") }

/**
 * One downloadable model. Files are pinned by URL *and* SHA-256, so a
 * download that does not match exactly is rejected.
 */
data class ModelSpec(
    val id: String,
    val title: String,
    val description: String,
    val fileName: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
    /** Lowest tier on which this model is recommended. */
    val recommendedFrom: Tier,
)

/** The models this app knows. All are MediaPipe Tasks models (Apache 2.0), version-pinned. */
object ModelCatalog {
    private const val BASE = "https://storage.googleapis.com/mediapipe-models"

    val GESTURES = ModelSpec(
        id = "gestures",
        title = "Hands & gestures",
        description = "Hand landmarks, where the index finger points, and gestures " +
            "(Thumb_Up, Open_Palm, Pointing_Up, Victory, Closed_Fist, ...).",
        fileName = "gesture_recognizer.task",
        url = "$BASE/gesture_recognizer/gesture_recognizer/float16/1/gesture_recognizer.task",
        sha256 = "97952348cf6a6a4915c2ea1496b4b37ebabc50cbbf80571435643c455f2b0482",
        sizeBytes = 8_373_440,
        recommendedFrom = Tier.STANDARD,
    )

    val FACES = ModelSpec(
        id = "faces",
        title = "Face detection (privacy blur)",
        description = "Finds faces so they can be blurred before an image leaves the phone.",
        fileName = "blaze_face_short_range.tflite",
        url = "$BASE/face_detector/blaze_face_short_range/float16/1/blaze_face_short_range.tflite",
        sha256 = "b4578f35940bf5a1a655214a1cce5cab13eba73c1297cd78e1a04c2380b0152f",
        sizeBytes = 229_746,
        recommendedFrom = Tier.BASIC,
    )

    val SEGMENTER = ModelSpec(
        id = "segmenter",
        title = "Object cut-out",
        description = "Point-prompted segmentation: isolate the part at a point and remove the background.",
        // tasks-vision 1.x needs the v2 bundle; the older magic_touch.tflite fails to load.
        fileName = "interactive_segmentation.task",
        url = "$BASE/interactive_segmenter_v2/magic_touch/int8/1/interactive_segmentation.task",
        sha256 = "38431bc66b883404e8397f74c3579404315b9b52b04a46c6346fe906a7309b03",
        sizeBytes = 30_525_312,
        recommendedFrom = Tier.HIGH,
    )

    val OBJECTS = ModelSpec(
        id = "objects",
        title = "Object detection",
        description = "EfficientDet-Lite0 (COCO classes). Replaceable with a custom model of the same format.",
        fileName = "efficientdet_lite0.tflite",
        url = "$BASE/object_detector/efficientdet_lite0/int8/1/efficientdet_lite0.tflite",
        sha256 = "0720bf247bd76e6594ea28fa9c6f7c5242be774818997dbbeffc4da460c723bb",
        sizeBytes = 4_602_795,
        recommendedFrom = Tier.STANDARD,
    )

    val ALL: List<ModelSpec> = listOf(GESTURES, FACES, SEGMENTER, OBJECTS)

    fun byId(id: String): ModelSpec? = ALL.firstOrNull { it.id == id.trim().lowercase() }

    fun recommended(tier: Tier): List<ModelSpec> = ALL.filter { it.recommendedFrom.ordinal <= tier.ordinal }
}
