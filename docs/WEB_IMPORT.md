# Reviewed web import

Library → Add Book → From web URL accepts a trusted HTTPS article or chapter URL. The preview keeps the selected textual headings, paragraphs, quotes and list items. Edit the title or uncheck sections before choosing Import. The library indexes a local EPUB and can open it offline. Identical selected content already in the library opens the existing book. Revised content can create a separate book without replacing its predecessor.

Enter up to five static HTTPS pages, one per line, in reading order. The review lists the effective source addresses and combines the selected text into one continuous EPUB chapter. A failed page or repeated effective address stops the import before publication. It supports pages with semantic article or main markup and a conservative HTML body fallback. It does not load images or third-party resources, run page scripts, sign into websites, or follow chapter links. HTTPS redirects are bounded, and a redirect must remain HTTPS. The response and extracted preview have independent size limits.

An active fetch and the current review draft survive activity recreation. After process death, start the preview again. Previously added EPUBs remain in the library.

## Feed subscriptions

Library → Add Book → Feed subscriptions accepts RSS 2, Atom and JSON Feed 1/1.1 over HTTPS. Preview recent entries before subscribing. Opening the feed list never fetches remote content. Refresh explicitly to check one subscription. A failed refresh preserves cached entries and their state. Single-page feeds can use ETag and Last-Modified validators. A refresh reads up to three pages and 200 entries.

An entry is new until its article preview is opened, seen after preview, saved after EPUB import, or failed after an unsuccessful open or import. A link-only entry uses the same article preview as a pasted URL. Full-content entries can be previewed from the cache. Unsubscribing clears that feed's cached metadata and leaves imported books available offline.
