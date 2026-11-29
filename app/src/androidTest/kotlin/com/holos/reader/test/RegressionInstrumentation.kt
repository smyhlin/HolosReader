package com.holos.reader.test

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.holos.reader.epub.BookDatabaseInstrumentedTests
import com.holos.reader.opds.OpdsInstrumentedTests
import com.holos.reader.tts.LiteRtRuntime
import java.io.PrintWriter
import java.io.StringWriter

/** Framework-only runner: reports Android's standard per-test instrumentation status protocol. */
class RegressionInstrumentation : Instrumentation() {
    private var verifyLiteRt = false
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        verifyLiteRt = arguments?.getString("verify_litert") == "true"
        start()
    }

    override fun onStart() {
        data class Case(val suiteName: String, val name: String, val run: () -> Unit)
        if (!targetContext.packageName.endsWith(".diagnostic")) {
            finish(Activity.RESULT_CANCELED, Bundle().apply {
                putString("shortMsg", "Regression tests require the Diagnostic application")
            })
            return
        }
        // Run catalog cases first so parser static initialization is exercised on a cold process.
        val cases = OpdsInstrumentedTests.cases().map {
            Case(OpdsInstrumentedTests::class.java.name, it.name, it.run)
        } + BookDatabaseInstrumentedTests.cases(targetContext).map {
            Case(BookDatabaseInstrumentedTests::class.java.name, it.name, it.run)
        }
        val selected = if (!verifyLiteRt) cases else listOf(Case("LiteRt", "rendersPinnedHolosBundleWithGpuProfile") {
            check(targetContext.packageName.endsWith(".litertlab.diagnostic"))
            check(LiteRtRuntime.available)
            LiteRtRuntime.open(targetContext).use { runtime ->
                check(runtime.sampleRate == 24000)
                var samples = 0
                var nonzero = false
                val utterance = runtime.encode("ˈbudʲ ˈɫaskɐ, zɐteɫefoˈnui̯te meˈnʲi ˈzau̯trɐ.", null, null, 1f)
                utterance.stream({ false }) { chunk ->
                    check(chunk.all(Float::isFinite))
                    samples += chunk.size
                    nonzero = nonzero || chunk.any { kotlin.math.abs(it) > 0.001f }
                }
                check(samples > 2400 && nonzero)
            }
        })
        var failed = 0
        val started = System.nanoTime()
        for ((index, case) in selected.withIndex()) {
            fun status() = Bundle().apply {
                putString("id", "InstrumentationTestRunner")
                putString("class", case.suiteName)
                putString("test", case.name)
                putInt("numtests", selected.size)
                putInt("current", index + 1)
            }
            sendStatus(1, status())
            try {
                case.run()
                sendStatus(0, status().apply { putString("stream", ".") })
            } catch (error: Throwable) {
                failed++
                val trace = StringWriter().also { error.printStackTrace(PrintWriter(it)) }.toString()
                sendStatus(if (error is AssertionError) -2 else -1, status().apply {
                    putString("stack", trace)
                    putString("stream", "\n${case.name}:\n$trace")
                })
            } finally {
                // Cancellation cases use a dedicated worker; do not let an unexpected interrupt
                // poison the remaining cases or Android's instrumentation result delivery.
                Thread.interrupted()
            }
        }
        val elapsed = (System.nanoTime() - started) / 1_000_000_000.0
        finish(Activity.RESULT_OK, Bundle().apply {
            putInt("tests", selected.size)
            putInt("failures", failed)
            putString("stream", if (failed == 0) {
                "\nTime: $elapsed\n\nOK (${selected.size} tests)\n"
            } else {
                "\nTime: $elapsed\n\nFAILURES!!!\nTests run: ${selected.size}, Failures: $failed\n"
            })
        })
    }
}
