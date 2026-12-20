package com.photocoach

import android.graphics.RectF
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.label.ImageLabeling
import com.google.mlkit.vision.label.defaults.ImageLabelerOptions
import com.google.mlkit.vision.objects.ObjectDetection
import com.google.mlkit.vision.objects.defaults.ObjectDetectorOptions

/** Runs on-device scene labelling + subject detection ~every 0.6s. */
class SceneAnalyzer(private val onResult: (Analysis) -> Unit) : ImageAnalysis.Analyzer {
    private val labeler = ImageLabeling.getClient(
        ImageLabelerOptions.Builder().setConfidenceThreshold(0.5f).build()
    )
    private val detector = ObjectDetection.getClient(
        ObjectDetectorOptions.Builder().setDetectorMode(ObjectDetectorOptions.STREAM_MODE).build()
    )
    private var last = 0L

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(proxy: ImageProxy) {
        val media = proxy.image
        val now = SystemClock.elapsedRealtime()
        if (media == null || now - last < 600) { proxy.close(); return }
        last = now

        val rot = proxy.imageInfo.rotationDegrees
        val w = (if (rot % 180 == 0) proxy.width else proxy.height).toFloat()
        val h = (if (rot % 180 == 0) proxy.height else proxy.width).toFloat()
        val luma = meanLuma(proxy)
        val input = InputImage.fromMediaImage(media, rot)

        labeler.process(input)
            .addOnSuccessListener { labels ->
                detector.process(input)
                    .addOnSuccessListener { objs ->
                        val b = objs.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }?.boundingBox
                        val box = b?.let { RectF(it.left / w, it.top / h, it.right / w, it.bottom / h) }
                        onResult(Analysis(labels.map { it.text to it.confidence }, box, luma))
                    }
                    .addOnCompleteListener { proxy.close() }
            }
            .addOnFailureListener { proxy.close() }
    }

    private fun meanLuma(p: ImageProxy): Float {
        val buf = p.planes[0].buffer
        var sum = 0L; var n = 0; var i = 0
        while (i < buf.limit()) { sum += buf.get(i).toInt() and 0xFF; n++; i += 97 }
        return if (n == 0) 128f else sum.toFloat() / n
    }
}
