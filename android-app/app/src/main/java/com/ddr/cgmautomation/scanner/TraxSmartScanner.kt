package com.ddr.cgmautomation.scanner

import android.content.Context
import android.net.Uri
import com.ddr.cgmautomation.parser.ScannedDeviceIds
import com.ddr.cgmautomation.parser.TraxSmartParser
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

object TraxSmartScanner {
    fun scanImageUri(context: Context, imageUri: Uri, onComplete: (Result<ScannedDeviceIds>) -> Unit) {
        val appCtx = context.applicationContext
        val image = runCatching { InputImage.fromFilePath(appCtx, imageUri) }.getOrElse { err ->
            onComplete(Result.failure(err))
            return
        }

        val collected = Collections.synchronizedList(mutableListOf<String>())
        val errors = Collections.synchronizedList(mutableListOf<String>())
        val latch = CountDownLatch(2)

        val barcodeScanner = BarcodeScanning.getClient()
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

        val textRecognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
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

        Thread {
            latch.await(15, TimeUnit.SECONDS)
            if (collected.isEmpty() && errors.isNotEmpty()) {
                onComplete(Result.failure(IllegalStateException(errors.joinToString("; "))))
            } else {
                onComplete(Result.success(TraxSmartParser.extractImeiAndIccid(collected.toList())))
            }
        }.apply {
            isDaemon = true
            start()
        }
    }
}
