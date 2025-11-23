package com.mmoshi.bisindoappapi

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Bundle
import android.util.Log
import android.widget.Button
import android.widget.TextView
import android.content.Intent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import androidx.core.graphics.createBitmap

class MainActivity : AppCompatActivity() {

    private val TAG = "SignClient"
    private lateinit var previewView: PreviewView
    private lateinit var tvPrediction: TextView
    private lateinit var btnSettings: Button
    private lateinit var btnFlip: Button
    private var usingBackCamera = true

    private val cameraExecutor = Executors.newSingleThreadExecutor()

    private val prefs by lazy { getSharedPreferences("app_settings", MODE_PRIVATE) }
    private val serverUrl: String
        get() = prefs.getString("api_url", "http://192.168.1.3:8000/predict")!!.trim()

    private val minIntervalMs = 100L
    private var lastSent = 0L
    private val client = OkHttpClient()
    private val coroutineScope = CoroutineScope(Dispatchers.IO + Job())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        supportActionBar?.hide()
        previewView = findViewById(R.id.previewView)
        tvPrediction = findViewById(R.id.tvPrediction)
        btnSettings = findViewById(R.id.btnSettings)
        btnFlip = findViewById(R.id.btnFlip)

        if (allPermissionsGranted()) {
            startCamera()
        } else {
            requestPermissionsLauncher.launch(REQUIRED_PERMISSIONS)
        }

        btnSettings.setOnClickListener {
            val intent = Intent(this, SettingsActivity::class.java)
            startActivity(intent)
        }

        btnFlip.setOnClickListener {
            usingBackCamera = !usingBackCamera
            startCamera()
        }
    }

    private val requestPermissionsLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        if (allPermissionsGranted()) {
            startCamera()
        } else {
            finish()
        }
    }

    private fun allPermissionsGranted() =
        REQUIRED_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(baseContext, it) == PackageManager.PERMISSION_GRANTED
        }

    private fun startCamera() {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val cameraProvider = cameraProviderFuture.get()
            val preview = Preview.Builder().build().also {
                it.setSurfaceProvider(previewView.surfaceProvider)
            }

            val imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()

            imageAnalysis.setAnalyzer(cameraExecutor, { imageProxy ->
                processImageProxy(imageProxy)
            })

            val cameraSelector =
                if (usingBackCamera) CameraSelector.DEFAULT_BACK_CAMERA
                else CameraSelector.DEFAULT_FRONT_CAMERA

            try {
                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(this, cameraSelector, preview, imageAnalysis)
            } catch (e: Exception) {
                Log.e(TAG, "Use case binding failed", e)
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun processImageProxy(imageProxy: ImageProxy) {
        val now = System.currentTimeMillis()
        if (now - lastSent < minIntervalMs) {
            imageProxy.close()
            return
        }
        lastSent = now

        val bmp = imageProxyToBitmap(imageProxy)
        imageProxy.close()

        val flipped = flipBitmapHorizontal(bmp)

        val baos = ByteArrayOutputStream()
        flipped.compress(Bitmap.CompressFormat.JPEG, 80, baos)
        val jpegBytes = baos.toByteArray()

        coroutineScope.launch {
            postFrame(jpegBytes)
        }
    }

    private fun imageProxyToBitmap(imageProxy: ImageProxy): Bitmap {
        // This uses the ImageProxy's planes to extract RGBA data (OUTPUT_IMAGE_FORMAT_RGBA_8888)
        val buffer = imageProxy.planes[0].buffer
        buffer.rewind()
        val bytes = ByteArray(buffer.capacity())
        buffer.get(bytes)
        val bitmap = createBitmap(imageProxy.width, imageProxy.height)
        bitmap.copyPixelsFromBuffer(java.nio.ByteBuffer.wrap(bytes))
        return rotateBitmapIfNeeded(bitmap, imageProxy.imageInfo.rotationDegrees)
    }

    private fun rotateBitmapIfNeeded(bitmap: Bitmap, rotationDegrees: Int): Bitmap {
        if (rotationDegrees == 0) return bitmap
        val matrix = Matrix()
        matrix.postRotate(rotationDegrees.toFloat())
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun flipBitmapHorizontal(bitmap: Bitmap): Bitmap {
        val matrix = Matrix()
        matrix.preScale(-1.0f, 1.0f)
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun postFrame(jpegBytes: ByteArray) {
        val requestBody = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("client_id", "android-client-1") // optionally unique per install
            .addFormDataPart("frame", "frame.jpg", RequestBody.create("image/jpeg".toMediaTypeOrNull(), jpegBytes))
            .build()

        val request = Request.Builder()
            .url(serverUrl)
            .post(requestBody)
            .build()

        client.newCall(request).enqueue(object: Callback {
            override fun onFailure(call: Call, e: IOException) {
                Log.e(TAG, "Network error", e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use {
                    if (!it.isSuccessful) {
                        Log.e(TAG, "Server error: ${it.code}")
                        return
                    }
                    val body = it.body?.string() ?: return
                    val action = extractJsonField(body, "action")
                    val sentence = extractJsonArrayField(body, "sentence")
                    runOnUiThread {
                        tvPrediction.text = if (action != "null" && action.isNotEmpty()) {
                            "Action: $action\nRecent: $sentence"
                        } else {
                            "No stable action yet\nRecent: $sentence"
                        }
                    }
                }
            }
        })
    }

    private fun extractJsonField(json: String, key: String): String {
        val regex = """"$key"\s*:\s*(?:(null)|"([^"]*)")""".toRegex()
        val m = regex.find(json)
        return when {
            m == null -> ""
            m.groups[1] != null -> "null"
            else -> m.groups[2]?.value ?: ""
        }
    }

    private fun extractJsonArrayField(json: String, key: String): String {
        val regex = """"$key"\s*:\s*\[([^]]*)]""".toRegex()
        val m = regex.find(json) ?: return "[]"
        val inner = m.groupValues[1].trim()
        return if (inner.isEmpty()) "[]"
        else inner.split(",").joinToString(",") { it.trim().trim('"') }
    }

    override fun onDestroy() {
        super.onDestroy()
        coroutineScope.cancel()
        cameraExecutor.shutdown()
    }

    companion object {
        private val REQUIRED_PERMISSIONS = arrayOf(Manifest.permission.CAMERA)
    }
}