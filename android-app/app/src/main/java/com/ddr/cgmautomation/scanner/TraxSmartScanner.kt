package com.ddr.cgmautomation.scanner

import android.content.Context
import android.net.Uri
import com.ddr.cgmautomation.parser.ScannedDeviceIds
import com.ddr.cgmautomation.parser.TraxSmartParser
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object TraxSmartScanner {
    fun scanImageUri(context: Context, imageUri: Uri, onComplete: (Result<ScannedDeviceIds>) -> Unit) {
        val appCtx = context.applicationContext
        Thread {
            val image = try {
                InputImage.fromFilePath(appCtx, imageUri)
            } catch (oom: OutOfMemoryError) {
                onComplete(Result.failure(IllegalStateException("Image too large to scan (out of memory).")))
                return@Thread
            } catch (err: Throwable) {
                onComplete(Result.failure(err))
                return@Thread
            }

            val collected = CopyOnWriteArrayList<String>()
            val errors = CopyOnWriteArrayList<String>()
            val latch = CountDownLatch(2)

            val barcodeScanner = BarcodeScanning.getClient()
            val bsStarted = runCatching {
                barcodeScanner.process(image)
                    .addOnSuccessListener { barcodes ->
                        for (bc in barcodes) {
                            bc.rawValue?.takeIf { it.isNotBlank() }?.let(collected::add)
                        }
                    }
                    .addOnFailureListener { err ->
                        errors.add(err.message ?: "Barcode scan failed")
                    }
                    .addOnCompleteListener {
                        runCatching { barcodeScanner.close() }
                        latch.countDown()
                    }
            }
            if (bsStarted.isFailure) {
                runCatching { barcodeScanner.close() }
                errors.add(bsStarted.exceptionOrNull()?.message ?: "Barcode scan failed")
                latch.countDown()
            }

            val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            val ocrStarted = runCatching {
                textRecognizer.process(image)
                    .addOnSuccessListener { visionText ->
                        if (visionText.text.isNotBlank()) {
                            collected.add(visionText.text)
                        }
                        for (block in visionText.textBlocks) {
                            if (block.text.isNotBlank()) collected.add(block.text)
                        }
                    }
                    .addOnFailureListener { err ->
                        errors.add(err.message ?: "OCR scan failed")
                    }
                    .addOnCompleteListener {
                        runCatching { textRecognizer.close() }
                        latch.countDown()
                    }
            }
            if (ocrStarted.isFailure) {
                runCatching { textRecognizer.close() }
                errors.add(ocrStarted.exceptionOrNull()?.message ?: "OCR scan failed")
                latch.countDown()
            }

            val completed = runCatching { latch.await(15, TimeUnit.SECONDS) }.getOrDefault(false)
            if (!completed && collected.isEmpty()) {
                onComplete(Result.failure(IllegalStateException("Image scan timed out. Try a clearer, smaller photo.")))
            } else if (collected.isEmpty() && errors.isNotEmpty()) {
                onComplete(Result.failure(IllegalStateException(errors.joinToString("; "))))
            } else {
                onComplete(Result.success(TraxSmartParser.extractImeiAndIccid(collected.toList())))
            }
        }.apply {
            isDaemon = true
            name = "trax-gallery-scan"
            start()
        }
    }
}
