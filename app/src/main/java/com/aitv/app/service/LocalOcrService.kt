package com.aitv.app.service

import android.graphics.Bitmap
import android.util.Log
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * 离线中文 OCR 服务（基于 ML Kit Bundled Chinese）：
 * 全本地运行、零网络请求；用于识别黑屏文字广告卡上的汉字/网址并与本地广告词库比对。
 */
object LocalOcrService {
    private const val TAG = "LocalOcrService"
    private const val OCR_TIMEOUT_MS = 2_500L

    private val recognizer: TextRecognizer by lazy {
        TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
    }

    /**
     * 识别位图中的文本；超时或异常安全返回 null，不中断播放流程。
     */
    suspend fun recognizeText(bitmap: Bitmap): String? {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return null
        return try {
            withTimeoutOrNull(OCR_TIMEOUT_MS) {
                suspendCancellableCoroutine { cont ->
                    val image = InputImage.fromBitmap(bitmap, 0)
                    recognizer.process(image)
                        .addOnSuccessListener { result ->
                            if (cont.isActive) {
                                cont.resume(result.text.trim().ifEmpty { null })
                            }
                        }
                        .addOnFailureListener { e ->
                            Log.d(TAG, "OCR failed: ${e.message}")
                            if (cont.isActive) cont.resume(null)
                        }
                        .addOnCanceledListener {
                            if (cont.isActive) cont.resume(null)
                        }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "recognizeText error: ${e.message}")
            null
        }
    }
}
