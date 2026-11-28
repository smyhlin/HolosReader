package com.holos.reader.test

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.holos.reader.epub.BookDatabaseInstrumentedTests
import java.io.PrintWriter
import java.io.StringWriter

/** Framework-only runner: reports Android's standard per-test instrumentation status protocol. */
class RegressionInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val suiteName = BookDatabaseInstrumentedTests::class.java.name
        if (!targetContext.packageName.endsWith(".diagnostic")) {
            finish(Activity.RESULT_CANCELED, Bundle().apply {
                putString("shortMsg", "Import regressions require the Diagnostic application")
            })
            return
        }
        val cases = BookDatabaseInstrumentedTests.cases(targetContext)
        var failed = 0
        val started = System.nanoTime()
        for ((index, case) in cases.withIndex()) {
            fun status() = Bundle().apply {
                putString("id", "InstrumentationTestRunner")
                putString("class", suiteName)
                putString("test", case.name)
                putInt("numtests", cases.size)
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
            putInt("tests", cases.size)
            putInt("failures", failed)
            putString("stream", if (failed == 0) {
                "\nTime: $elapsed\n\nOK (${cases.size} tests)\n"
            } else {
                "\nTime: $elapsed\n\nFAILURES!!!\nTests run: ${cases.size}, Failures: $failed\n"
            })
        })
    }
}
