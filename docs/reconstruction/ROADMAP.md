# MMRL clean fork reconstruction
The upstream and donor identities are pinned in source-identities.json. The donor is read-only. The target is repository ID 1505100858, not the legacy repository ID 1463338730. A local checkout with a stale URL must also pass commit/tree lineage checks.
## Scope
Retain root module management, native GitHub and KernelSU-style sources, reliable refresh and downloads, two-slot concurrency, background recovery, version policies, snapshots, unified browsing, accessible modern UI and Monet. Exclude Tasker, Activity/history UI and historical operation ledger, LSPosed, Debug Workbench, AshReXcue and the custom theme engine. Minimal durable state for active work and reconciliation is not an Activity ledger.
## Overlays
| Overlay | Acceptance scope | Status |
| --- | --- | --- |
| OV01 | Independent identity, dependency availability, hosted baseline | CI_PASSED / MERGED |
| OV02 | Hybrid patch reconstruction, ownership, exact intermediate/final trees, CI | CI_PASSED / MERGED |
| OV03 | Module identity, provenance, network foundations | CI_PASSED / MERGED |
| OV04 | Native and KernelSU catalog adapter compatibility | CI_PASSED / MERGED |
| OV05 | Native GitHub release and nightly sources, selection and artifact policies | CI_PASSED / MERGED |
| OV06 | Refresh, cached fallback, partial failure and scheduling | CI_PASSED / MERGED |
| OV07 | Atomic downloads, verification, publication and reuse | CI_PASSED / MERGED; DEVICE VERIFICATION PENDING |
| OV08 | Two-slot queue, progress, cancellation and batch results | CI_PASSED / MERGED; DEVICE VERIFICATION PENDING |
| OV09 | Background execution, crash/reboot reconciliation, durable active state | CI_PASSED / MERGED; DEVICE VERIFICATION PENDING |
| OV10 | Update policies across all sources and operations | CI_PASSED / MERGED; DEVICE VERIFICATION PENDING |
| OV11 | Module inventory snapshots and accurate comparison | CI_PASSED / MERGED; DEVICE VERIFICATION PENDING |
| OV12 | Unified browser domain and cross-source deduplication | CI_PASSED / MERGED; DEVICE VERIFICATION PENDING |
| OV13 | Integrated unified browser UI and genuine actions | CI_PASSED / MERGED; DEVICE VERIFICATION PENDING |
| OV14 | Flat module browser UI, improved navigation, density and accessibility | CI_PASSED / MERGED; UX hotfix hosted/device verification pending |
| OV15 | Monet with pre-Android 12 fallback | CI_PASSED / MERGED; DEVICE VERIFICATION PENDING |
| OV16 | Integrated acceptance and regression remediation | PLANNED |
| OV17 | Upstream synchronization, replay, reversal and reconstruction qualification | PLANNED |
| OV18 | Hosted builds, signing, instrumentation, device and release acceptance | PLANNED |

Each overlay must implement all applicable requirements and qualify its integration.
Hosted tests and real-device acceptance remain separate from static and local evidence.
No package is a production milestone delivery while promised functionality is missing.
