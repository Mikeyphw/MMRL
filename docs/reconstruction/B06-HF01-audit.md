# B06 UX hotfix 1
Predecessor: PR #6 merged at 55d7d924ac50c200276211d8f5354bdb48974e7f; exact local tree c86a05481bf8a84cdab42acc916a805d7097b8ba. PR CI 50942349010 passed; master has no file differences.

| User feedback | Root cause / implementation | Verification |
|---|---|---|
| Bordered status badges | AssistChip used an outlined shape; replace status chips with borderless IconButton glyphs with accessible labels, preserving 48dp touch targets and the exact same dialog/actions. Source, update, policy and problem icons use theme roles. | Source inspection; device visual/TalkBack pending. |
| No source and Disabled are not issues | Remove normal installed-only and disabled states from BrowserProblem creation and the enum; the ordinary state filter and switch remain, source absence is informational in details. Genuine offline/source failures still count. | UnifiedBrowserTest normal and negative cases, problem view, and disabled-state filter. |
| Repository list filters have no effect | Two distinct preference composition locals caused list sorting to use defaults. Unify them, stream catalog and direct update state reactively, share sorting/search/status projection, remove duplicate query filtering, correct category toggle, recompute display labels rather than retaining remembered labels. Implement real size sort and status filters; compact supports category/stars, detailed supports showIcon, cover is only selectable in detailed mode. | RepositoryListingTest exercises sorting, pins, status/search conjunction, and label removal/reappearance. Hosted tests and actual mobile interaction pending. |

No changes to root authorization, version-policy enforcement, queue or install confirmation. The added status filter applies to module lists, not the repository home preview or individual module lookup.
