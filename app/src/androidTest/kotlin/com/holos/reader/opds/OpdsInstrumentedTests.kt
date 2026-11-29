package com.holos.reader.opds

import android.os.Handler
import android.os.Looper
import java.net.URI
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Runs against Android's ICU regexes, XML parser and task/main-thread runtime without networking. */
object OpdsInstrumentedTests {
    data class Case(val name: String, val run: () -> Unit)

    fun cases(): List<Case> = listOf(
        Case("coldAtomAndJsonParsersExpandSearchTemplatesOnAndroid", ::coldAtomAndJsonParsersExpandSearchTemplatesOnAndroid),
        Case("parserInitializationFailureReachesMainThreadCompletion", ::parserInitializationFailureReachesMainThreadCompletion),
    )

    private fun coldAtomAndJsonParsersExpandSearchTemplatesOnAndroid() {
        val source = URI("https://catalog.test/opds/feed")
        // This must be the first OpdsCatalog access in the instrumentation process. Desktop
        // Java accepts a bare closing brace that Android ICU rejects during object initialization.
        val atom = OpdsCatalog.feed("""
            <feed xmlns="http://www.w3.org/2005/Atom">
              <title>Atom catalog</title>
              <link rel="search" type="application/atom+xml" href="search?q={searchTerms?}&amp;lang={language?}"/>
              <entry><title>Authors</title><link type="application/atom+xml" href="authors"/></entry>
              <entry xml:base="/books/"><title>Лісова пісня</title><author><name>Леся Українка</name></author>
                <link rel="http://opds-spec.org/acquisition/open-access" type="application/epub+zip" href="book.epub"/>
              </entry>
            </feed>
        """.trimIndent().byteInputStream(), source)
        equal("Atom catalog", atom.title, "Atom title")
        equal(URI("https://catalog.test/opds/authors"), atom.entries[0].catalog, "Atom navigation")
        equal(URI("https://catalog.test/books/book.epub"), atom.entries[1].epub, "Atom XML base")
        equal(listOf("Леся Українка"), atom.entries[1].authors, "Atom author")
        val template = atom.search as? OpdsSearch.Template ?: error("Missing Atom search")
        equal(
            URI("https://catalog.test/opds/search?q=sea%20%2F%20sky%20%26&lang="),
            OpdsCatalog.searchUrl(template.base, template.href, "sea / sky &"),
            "Optional Atom search term and parameter",
        )
        val description = """
            <OpenSearchDescription xmlns="http://a9.com/-/spec/opensearch/1.1/">
              <Url type="application/atom+xml" template="search?q={searchTerms}&amp;lang={language?}"/>
            </OpenSearchDescription>
        """.trimIndent().byteInputStream()
        equal(
            URI("https://catalog.test/opds/search?q=%D0%BB%D1%96%D1%81%20%26%20%23&lang="),
            OpdsCatalog.search(description, source, "ліс & #"),
            "Required Atom search term and UTF-8 encoding",
        )

        val json = OpdsCatalog.feed("""
            {"metadata":{"title":"JSON catalog","numberOfItems":2},
             "links":[{"rel":"search","href":"search{?query,title,author}","templated":true,"type":"application/opds+json"}],
             "navigation":[{"title":"Authors","href":"/authors","type":"application/opds+json"}],
             "publications":[{"metadata":{"title":"Book","author":{"name":"Author"}},
                "links":[{"rel":"http://opds-spec.org/acquisition","href":"book.epub","type":"application/epub+zip"}]}]}
        """.trimIndent().byteInputStream(), source)
        equal("JSON catalog", json.title, "JSON title")
        equal(2L, json.total, "JSON numberOfItems")
        equal(URI("https://catalog.test/authors"), json.entries[0].catalog, "JSON navigation")
        equal(URI("https://catalog.test/opds/book.epub"), json.entries[1].epub, "JSON EPUB")
        val jsonTemplate = json.search as? OpdsSearch.UriTemplate ?: error("Missing JSON search")
        equal(
            URI("https://catalog.test/opds/search?query=sea%20%2F%20sky"),
            OpdsJsonCatalog.searchUrl(jsonTemplate.base, jsonTemplate.href, "sea / sky"),
            "JSON query expansion omits unset filters",
        )
        equal(
            URI("https://catalog.test/find?lang=uk&query=two%20words"),
            OpdsJsonCatalog.searchUrl(source, "/find?lang=uk{&query,author}", "two words"),
            "JSON query continuation",
        )
        equal(
            URI("https://catalog.test/find/sea%2Fsky"),
            OpdsJsonCatalog.searchUrl(source, "/find/{query}", "sea/sky"),
            "JSON path expansion",
        )
        equal(null, OpdsJsonCatalog.searchUrl(source, "/find{+query}", "unsafe/value"), "Unsupported expansion")
    }

    private fun parserInitializationFailureReachesMainThreadCompletion() {
        val worker = Executors.newSingleThreadExecutor()
        val main = Handler(Looper.getMainLooper())
        try {
            for (expected in listOf(ExceptionInInitializerError::class.java, NoClassDefFoundError::class.java)) {
                val finished = CountDownLatch(1)
                val failure = AtomicReference<Throwable?>()
                val deliveredOnMain = AtomicBoolean()
                val task = OpdsTask({ BrokenCatalog.value }) { result ->
                    check(main.post {
                        deliveredOnMain.set(Looper.myLooper() === Looper.getMainLooper())
                        failure.set(result.exceptionOrNull())
                        finished.countDown()
                    })
                }
                worker.execute(task)
                check(finished.await(5, TimeUnit.SECONDS)) { "Parser failure left completion pending" }
                check(expected.isInstance(failure.get())) { "Expected ${expected.simpleName}, got ${failure.get()}" }
                check(deliveredOnMain.get()) { "Completion did not reach the main thread" }
                check(task.isDone) { "Failed operation is still pending" }
            }
        } finally {
            worker.shutdown()
            check(worker.awaitTermination(5, TimeUnit.SECONDS)) { "Catalog worker did not finish" }
        }
    }

    private object BrokenCatalog {
        val value: String = initialize()
        private fun initialize(): String = throw IllegalArgumentException("Synthetic parser initialization failure")
    }

    private fun equal(expected: Any?, actual: Any?, message: String) {
        if (expected != actual) throw AssertionError("$message: expected <$expected>, actual <$actual>")
    }
}
