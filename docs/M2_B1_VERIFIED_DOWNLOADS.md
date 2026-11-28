# M2-B1 — verified module downloads

First delivery of the MMRL download engine: existing module catalogue and installer routes continue to use the verified published File. HTTPS GET uses identity encoding, no partial responses or cache, and bounded duration. The service admits at most 64 requests and two active transfers. Each request has its own cancellation token and notification. Private staging checks size, ZIP entry names, central/local structure and CRC, then binds a SHA-256 digest. This is transfer integrity, not publisher authenticity. Existing destinations are refused rather than accepted as successful downloads.

Publication: Android 30+ uses an owned MediaStore pending row, exact name/path, fsync and digest readback before and after publication; older supported APIs use a sibling stage and native no-replace move/link. No direct overwrite or silent fallback. A failed or ambiguous publication never launches the installer. Activity persistence precedes successful callbacks, and interrupted outcomes remain eligible for reconciliation. Device acceptance must exercise scoped-storage behavior, notification permissions, cancellation and service lifecycle; the JVM and host JNI tests do not establish Android behavior.

Persistent queue, retry, resumable transfers, and source management remain subsequent roadmap scope. No change to KSP versions, required workflows, release criteria or shared gitlink.

Native isolated apply validates the exact staged gitlink and source contracts. The recursive Shared checkout test is also mandatory in the independent full source qualification and on the owner host before native dispatch, since native transient worktrees do not populate submodules. Hosted CI retains the complete recursive test roster.
