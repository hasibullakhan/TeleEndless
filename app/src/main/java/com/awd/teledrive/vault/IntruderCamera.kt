package com.awd.teledrive.vault

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import java.io.ByteArrayOutputStream

/** Takes one picture with the front camera. Never throws: [onResult] gets null when it did not work. */
object IntruderCamera {
    fun capture(context: Context, owner: LifecycleOwner, onResult: (ByteArray?) -> Unit) {
        try {
            val future = ProcessCameraProvider.getInstance(context)
            future.addListener({
                try {
                    val provider = future.get()
                    if (!provider.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA)) {
                        onResult(null)
                        return@addListener
                    }
                    val imageCapture = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .build()
                    provider.unbindAll()
                    provider.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, imageCapture)
                    // A short pause lets the camera set its exposure.
                    Handler(Looper.getMainLooper()).postDelayed({
                        if (!owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                            try { provider.unbindAll() } catch (_: Exception) {}
                            onResult(null)
                            return@postDelayed
                        }
                        try {
                            imageCapture.takePicture(
                                ContextCompat.getMainExecutor(context),
                                object : ImageCapture.OnImageCapturedCallback() {
                                    override fun onCaptureSuccess(image: ImageProxy) {
                                        val rotation = image.imageInfo.rotationDegrees
                                        val bytes: ByteArray? = try {
                                            val buffer = image.planes[0].buffer
                                            ByteArray(buffer.remaining()).also { buffer.get(it) }
                                        } catch (_: Exception) {
                                            null
                                        } finally {
                                            image.close()
                                            try { provider.unbindAll() } catch (_: Exception) {}
                                        }
                                        if (bytes == null) {
                                            onResult(null)
                                            return
                                        }
                                        val mainHandler = Handler(Looper.getMainLooper())
                                        Thread {
                                            val jpeg = try {
                                                rotated(bytes, rotation)
                                            } catch (_: Exception) {
                                                null
                                            }
                                            mainHandler.post { onResult(jpeg) }
                                        }.start()
                                    }

                                    override fun onError(exception: ImageCaptureException) {
                                        try { provider.unbindAll() } catch (_: Exception) {}
                                        onResult(null)
                                    }
                                }
                            )
                        } catch (_: Exception) {
                            try { provider.unbindAll() } catch (_: Exception) {}
                            onResult(null)
                        }
                    }, 700L)
                } catch (_: Exception) {
                    onResult(null)
                }
            }, ContextCompat.getMainExecutor(context))
        } catch (_: Exception) {
            onResult(null)
        }
    }

    private fun rotated(jpeg: ByteArray, degrees: Int): ByteArray {
        val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return jpeg
        val turned = if (degrees == 0) {
            bitmap
        } else {
            Bitmap.createBitmap(
                bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees.toFloat()) }, true
            )
        }
        return try {
            val out = ByteArrayOutputStream()
            turned.compress(Bitmap.CompressFormat.JPEG, 80, out)
            out.toByteArray()
        } finally {
            if (turned !== bitmap) turned.recycle()
            bitmap.recycle()
        }
    }
}
