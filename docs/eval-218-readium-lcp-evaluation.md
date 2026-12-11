# Evaluation: Readium LCP for Licensed Library Publications (#218)

- **Issue:** [smyhlin/HolosReader#218](https://github.com/smyhlin/HolosReader/issues/218)
- **Baseline Commit:** `58565088ad0bc4fd5b575dd769fff4808a4705b8` (`dev`)
- **Decision Status:** **Decision-Complete — Deferred / Externally Blocked (Ready to Close as Scoped Evaluation)** — Legitimate Readium LCP integration requires an external commercial/membership certification agreement with EDRLab, a closed-source/NDA-governed `liblcp` certified profile, and provider-approved test licenses unavailable in this open-source repository.

## 1. Executive Decision

**Decision: Do NOT integrate Readium LCP into open-source HolosReader core.**

1. **External Licensing & Certification Dependency (Hard Blocker):** Production Readium LCP decryption requires an active **EDRLab LCP Implementer / Certified App** agreement and a certified `liblcp` profile (`client_certificate` / proprietary `liblcp` binary). Open-source builds distributed via GitHub Releases cannot ship a valid EDRLab-certified `liblcp` profile or embed private client keys without violating EDRLab's LCP Compliance & Security Requirements.
2. **No Provider-Approved Test Licenses Available:** Neither EDRLab sandbox `.lcpl` licenses nor a certified `liblcp` native library are present in this repository or build environment. Per project policy, no unauthorized decryption, DRM circumvention, or unverified mock DRM is acceptable.
3. **Framework & Dependency Conflict (`android.useAndroidX=false`):** The official `org.readium.kotlin-toolkit:readium-lcp` module depends on AndroidX (`androidx.core`, `androidx.fragment`, `androidx.security`), Kotlin Coroutines, and native `liblcp` `.so` libraries across ABIs, conflicting directly with HolosReader's zero-AndroidX architecture (`AGENTS.md` §1).
4. **Current Honest Behavior Preserved:** HolosReader already inspects `META-INF/encryption.xml` in `EpubStreamingParser.parsePackage` (`FIX-12`, `FIX-14`), cleanly separating **DRM-protected entries** (`PackageDiagnostics.drmProtectedEntries`) from **IDPF/Adobe font obfuscation** (`http://www.idpf.org/2008/embedding`, `http://ns.adobe.com/pdf/enc#RC`). All DRM-protected publications fail closed with a clear limitation message.

## 2. Technical & Operational Obligations (If Ever Re-Evaluated in a Certified Flavor)

If a future organizationally backed, EDRLab-certified distribution flavor of HolosReader is pursued, it must satisfy all of the following obligations before enabling `.lcpl` ingestion:

### 2.1 EDRLab Dependencies & Compliance Obligations
- **Membership & Certification:** Obtain EDRLab LCP implementation license, pass EDRLab's official LCP compliance test suite, and integrate the official native `liblcp` binary provided under NDA.
- **License Status Document (LSD) Lifecycle:** Implement HTTPS client support for LSD `register`, `renew`, `return`, and `status` endpoints (`active`, `ready`, `revoked`, `returned`, `cancelled`, `expired`), respecting server-side loan expiry and revocation dates.
- **No Unlicensed Fallback:** Never attempt partial decryption or bypass `META-INF/license.lcpl` / `META-INF/encryption.xml`.

### 2.2 Storage, Passphrase, & Offline Rights Enforcement
- **Passphrase Handling:** Prompt user with the license's `encryption.user_key.text_hint`; derive SHA-256 `user_key` inside `liblcp`; handle wrong passphrases with clear retry feedback and zero crash; never log passphrases or raw content keys.
- **Encrypted Local Storage:** Store the `.epub` / `.lcpl` package encrypted on disk inside app-private storage (`filesDir`); decrypt XHTML/resources **strictly in memory per read** (`EpubSession`)—never write decrypted chapters to `BookDatabase` FTS tables, disk caches, or portable backups (`PORTABLE_BACKUP_AND_ANNOTATIONS.md`).
- **Offline Reading & Expiration:** Permit offline reading only while the verified local license `rights.end` timestamp is valid (using monotonic/server-anchored clock checks to prevent trivial clock rollback where required by EDRLab); enforce immediate lock-out on expiry or return.

### 2.3 Rights-Aware Restrictions on Quotes, Audio Exports, & Saved Narration
HolosReader's signature features directly intersect LCP `rights` fields (`print`, `copy`, `tts`, `start`, `end`):

| HolosReader Feature | LCP Right / Policy | Required Enforcement |
| --- | --- | --- |
| **User Quotes / Copy / Markdown Export** | `rights.copy` (character budget) | Enforce cumulative copied/exported character quota via `liblcp`; disable bulk quote export and portable backup inclusion of passage excerpts when `copy == 0` or budget exhausted. |
| **Offline Saved Narration (`AudioCacheRecipe`)** | `rights.tts` + DRM anti-extraction | **Disable persistent plaintext WAV/Opus/M4B export (`#285`)** for LCP-protected books; any live TTS audio frames must remain ephemeral in memory (never exported to shared storage). |
| **Live Read-Aloud (Holos / Supertonic TTS)** | `rights.tts` & Accessibility (Marrakesh Treaty / EPUB Accessibility) | Allow ephemeral on-device live TTS when permitted by `rights.tts` or applicable accessibility policy; **never send decrypted LCP passages to remote `HolosReaderServer` endpoints** without explicit rights clearance. |
| **Book Search Index (`BookSearchIndex`)** | Plaintext extraction restriction | Disable persistent plaintext SQLite search index for LCP books (or encrypt index with the ephemeral session key) so decrypted book text is never persisted in SQLite. |

### 2.4 Clear Limitation for Other DRM Systems
HolosReader explicitly reports unsupported DRM without attempting circumvention for:
- **Readium LCP** (`META-INF/license.lcpl` / `http://readium.org/2014/01/lcp`) — *"This book uses Readium LCP protection, which is not supported in this open-source build."*
- **Adobe ADEPT** (`META-INF/rights.xml` / `adept:encrypted`) — *"Adobe DRM-protected books are not supported."*
- **Kindle DRM / KFX** (`encryption_type != 0`, `EA DRMION`) & **Apple FairPlay** (`sinf.xml`) — *"DRM-protected store books are not supported. Import a DRM-free EPUB."*

## 3. Unblock Conditions

Re-open LCP implementation only if **all three** prerequisites are met:
1. Project maintainer obtains an official EDRLab LCP implementer license and certified `liblcp` artifacts + provider-approved test `.lcpl` fixtures.
2. A separate Gradle product flavor isolates `liblcp` / AndroidX (if required) without polluting the zero-AndroidX open-source release build.
3. All rights-enforcement boundaries in §2.3 (disabled M4B export, disabled remote server TTS, ephemeral decryption, quote quota enforcement) are covered by automated tests against EDRLab test licenses.

## 4. References

- [EDRLab Readium LCP Specification & Compliance](https://www.edrlab.org/readium-lcp/)
- [Readium Kotlin Toolkit (`readium-lcp`)](https://github.com/readium/kotlin-toolkit)
- HolosReader `EpubStreamingParser.kt` (`PackageDiagnostics.drmProtectedEntries`, `FIX-12`, `FIX-14`)
