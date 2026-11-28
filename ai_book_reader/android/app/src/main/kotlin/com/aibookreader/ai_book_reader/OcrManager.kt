package com.aibookreader.ai_book_reader

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.min
import kotlin.math.sqrt

object OcrManager {
    private const val TAG = "RaiderOcrManager"
    private val ocrMutex = Mutex()

    private fun is32BitDevice(): Boolean {
        return Build.SUPPORTED_64_BIT_ABIS.isEmpty()
    }

    private fun maxBitmapDimension(): Int = if (is32BitDevice()) 1440 else 1800

    private fun maxBitmapPixels(): Int = if (is32BitDevice()) 1_800_000 else 3_000_000

    private fun computeSafeDimensions(
        rawWidth: Int,
        rawHeight: Int,
        desiredScale: Float = 2.0f,
        maxDim: Int = maxBitmapDimension(),
        maxPixels: Int = maxBitmapPixels()
    ): Pair<Int, Int> {
        val w = rawWidth.coerceAtLeast(1).toFloat()
        val h = rawHeight.coerceAtLeast(1).toFloat()
        var scale = desiredScale

        val maxSide = maxOf(w, h)
        if (maxSide * scale > maxDim) {
            scale = min(scale, maxDim / maxSide)
        }

        val totalPixels = w * h * scale * scale
        if (totalPixels > maxPixels) {
            scale = min(scale, sqrt(maxPixels / (w * h)))
        }

        val outW = (w * scale).toInt().coerceAtLeast(1)
        val outH = (h * scale).toInt().coerceAtLeast(1)
        return outW to outH
    }

    fun isAvailable(): Boolean {
        return true
    }

    suspend fun ocrPdfPages(
        filePath: String,
        startPage: Int = 0,
        endPage: Int = -1,
        maxPages: Int = 200
    ): List<Map<String, Any>> = ocrMutex.withLock {
        withContext(Dispatchers.IO) {
            val file = File(filePath)
            if (!file.exists()) {
                Log.e(TAG, "File does not exist: $filePath")
                return@withContext emptyList()
            }

            val pfd = try {
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            } catch (t: Throwable) {
                Log.e(TAG, "Error opening PDF file descriptor: ${t.message}", t)
                return@withContext emptyList()
            }

            val recognizer = try {
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to initialize ML Kit TextRecognizer: ${t.message}", t)
                try {
                    pfd.close()
                } catch (_: Throwable) {}
                return@withContext emptyList()
            }

            val results = mutableListOf<Map<String, Any>>()

            try {
                PdfRenderer(pfd).use { renderer ->
                    val totalPages = renderer.pageCount
                    if (totalPages == 0) return@use

                    val actualStart = startPage.coerceIn(0, totalPages - 1)
                    val targetEnd = if (endPage < 0 || endPage >= totalPages) totalPages - 1 else endPage
                    val actualEnd = targetEnd.coerceIn(actualStart, totalPages - 1)

                    var processedCount = 0
                    for (pageIndex in actualStart..actualEnd) {
                        if (processedCount >= maxPages) {
                            Log.d(TAG, "Reached maxPages limit of $maxPages")
                            break
                        }

                        var recognizedText = ""
                        try {
                            renderer.openPage(pageIndex).use { page ->
                                val (targetW, targetH) = computeSafeDimensions(page.width, page.height)
                                recognizedText = renderAndRecognizePage(
                                    page = page,
                                    recognizer = recognizer,
                                    width = targetW,
                                    height = targetH,
                                    pageIndex = pageIndex,
                                    totalPages = totalPages
                                )
                            }
                        } catch (oom: OutOfMemoryError) {
                            Log.w(TAG, "OOM on page $pageIndex, retrying with reduced resolution", oom)
                            System.gc()
                            try {
                                renderer.openPage(pageIndex).use { page ->
                                    val (smallW, smallH) = computeSafeDimensions(
                                        page.width,
                                        page.height,
                                        desiredScale = 1.0f,
                                        maxDim = 960,
                                        maxPixels = 900_000
                                    )
                                    recognizedText = renderAndRecognizePage(
                                        page = page,
                                        recognizer = recognizer,
                                        width = smallW,
                                        height = smallH,
                                        pageIndex = pageIndex,
                                        totalPages = totalPages
                                    )
                                }
                            } catch (t: Throwable) {
                                Log.e(TAG, "Retry failed for page $pageIndex: ${t.message}", t)
                            }
                        } catch (t: Throwable) {
                            Log.e(TAG, "Error processing page $pageIndex: ${t.message}", t)
                        }

                        results.add(
                            mapOf(
                                "pageIndex" to pageIndex,
                                "pageNumber" to (pageIndex + 1),
                                "text" to recognizedText
                            )
                        )
                        processedCount++
                    }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "PdfRenderer error on $filePath: ${t.message}", t)
            } finally {
                try {
                    recognizer.close()
                } catch (_: Throwable) {}
                try {
                    pfd.close()
                } catch (_: Throwable) {}
            }

            results
        }
    }

    private fun renderAndRecognizePage(
        page: PdfRenderer.Page,
        recognizer: com.google.mlkit.vision.text.TextRecognizer,
        width: Int,
        height: Int,
        pageIndex: Int,
        totalPages: Int
    ): String {
        var bitmap: Bitmap? = null
        return try {
            bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bitmap.eraseColor(Color.WHITE) // White background for clean text contrast
            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

            val inputImage = InputImage.fromBitmap(bitmap, 0)
            val visionText = Tasks.await(recognizer.process(inputImage))
            val recognized = visionText.text.trim()
            Log.d(TAG, "OCR page ${pageIndex + 1}/$totalPages (${width}x$height): extracted ${recognized.length} chars")
            recognized
        } finally {
            try {
                if (bitmap != null && !bitmap.isRecycled) {
                    bitmap.recycle()
                }
            } catch (_: Throwable) {}
        }
    }

    suspend fun ocrImage(
        context: Context,
        imagePath: String
    ): String = ocrMutex.withLock {
        withContext(Dispatchers.IO) {
            val file = File(imagePath)
            if (!file.exists()) return@withContext ""

            val recognizer = try {
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to initialize ML Kit TextRecognizer: ${t.message}", t)
                return@withContext ""
            }

            var bitmap: Bitmap? = null
            try {
                val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(imagePath, boundsOpts)

                val maxDim = maxBitmapDimension()
                var sampleSize = 1
                while (boundsOpts.outWidth / sampleSize > maxDim || boundsOpts.outHeight / sampleSize > maxDim) {
                    sampleSize *= 2
                }

                val decodeOpts = BitmapFactory.Options().apply {
                    inSampleSize = sampleSize
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                }
                bitmap = BitmapFactory.decodeFile(imagePath, decodeOpts)
                if (bitmap == null) {
                    Log.e(TAG, "Failed to decode image bitmap: $imagePath")
                    return@withContext ""
                }

                val inputImage = InputImage.fromBitmap(bitmap, 0)
                val visionText = Tasks.await(recognizer.process(inputImage))
                visionText.text.trim()
            } catch (t: Throwable) {
                Log.e(TAG, "Failed OCR for image $imagePath: ${t.message}", t)
                ""
            } finally {
                try {
                    if (bitmap != null && !bitmap.isRecycled) {
                        bitmap.recycle()
                    }
                } catch (_: Throwable) {}
                try {
                    recognizer.close()
                } catch (_: Throwable) {}
            }
        }
    }
}
