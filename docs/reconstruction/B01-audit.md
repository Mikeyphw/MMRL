# B01 foundation audit (unpublished)

| Scope | Implementation / integration | Evidence | Remaining verification |
| --- | --- | --- | --- |
| OV01 fork identity | Independent application ID, release feed, APK naming, public dependency adapters and hosted workflow. Upstream documentation and community endpoints remain upstream resources. | Source review; donor compatibility adapters retained. | Hosted Android compilation, debug APK inspection, terminal and description rendering on device; release signing requires an owner key. |
| OV02 reconstruction | Locked upstream, ordered path ownership, exact intermediate and final trees, retained-file hashes, reversal, deterministic export. CI runs verifier and regression tests before Android build. | Local reconstruction/reversal and positive/negative Python tests. | Hosted execution of the same committed source. |
| OV03 catalog ingress | Normalized HTTPS URL; bounded catalog and update JSON; catalog format, physical IDs, duplicate IDs/version codes and artifact URL checks; shared cancellation-aware transport. | Kotlin regression source for supported and refused inputs, transport success/error/cancellation; local source audit. | Hosted JVM execution. |
| OV03 source ownership | Ownership assigned from the registered repository, not catalog payload. Per-source reads use per-source versions; deterministic aggregate representative; database replacement/removal transactions and no recreation on deleted refresh. | Android Room instrumentation covers two sources, forced SQL write failure and deleted-source refresh. | Compile and execute instrumentation against Android. |
| OV03 network download boundary | Existing download service uses bounded HTTPS transport, response closure and cancellation. | Source review; network bound tests. | Hosted tests and real-device transfer. Atomic file publication, progress lifecycle and queue are OV07–OV09, not provided by B01. |

The new application uses the legacy fork's application-ID family; compatibility with installed legacy versions depends on their signing certificates and database history. No legacy data migration or upgrade acceptance has been claimed. The private-artifact replacements are inherited from the donor, not a claim of full terminal PTY equivalence.

No milestone is fully qualified by this document. Android code was not compiled in the source-editing environment; the hosted workflow includes JVM tests, debug APK and instrumentation APK builds. Real-device instrumentation remains a separate gate.
