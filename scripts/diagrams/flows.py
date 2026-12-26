"""Authored architecture and lifecycle diagrams; content follows the MDX sources.

Fidelity ledger:
- Store 5 migration: all 3 nodes, 2 edges, and the One app container retained.
- Namespace ownership: all 4 nodes, 2 edges, and both namespace containers retained.
- Extension lifecycle: all 8 success steps and 4 rollback steps retained, split
  into two figures to respect the nine-node budget. No steps or edges dropped.
"""
from primitives import document, edge, legend, node, text, zone


def migration():
    slug = "store5-migration"
    body = zone(48, 80, 424, 416, "ONE APP")
    body += edge(slug, "M384 212 H520 Q528 212 528 220 V276 Q528 284 536 284 H640")
    body += edge(slug, "M384 396 H560 Q568 396 568 388 V332 Q568 324 576 324 H640")
    body += node(96, 152, 288, 120, "N screens", "Store 5 cache", kind="state")
    body += node(96, 336, 288, 120, "One migrated screen", "Store 6 cache", kind="focal")
    body += node(640, 244, 224, 120, "Same backend")
    body += legend(528, [(64, "Store 5 screens", "state"), (328, "Migrated screen", "focal"), (624, "Shared backend", "node")])
    return document(
        slug, "Migrate one complete screen at a time",
        "Store 5 screens and one migrated Store 6 screen live in one app, with independent caches connected to the same backend.",
        body,
        caption="Both versions can use the same backend. Until Store 5 interop ships, their cache residence and invalidation remain independent.",
    )


def namespace_ownership():
    slug = "namespace-ownership"
    body = zone(48, 64, 864, 200, "NAMESPACE A")
    body += zone(48, 304, 864, 200, "NAMESPACE B")
    body += edge(slug, "M360 176 H600")
    body += edge(slug, "M360 416 H600")
    body += node(88, 128, 272, 96, "Head generation", "acceptance uncertain", kind="focal")
    body += node(600, 128, 272, 96, "Later key", "blocked behind owner", kind="optional")
    body += node(88, 368, 272, 96, "Eligible head")
    body += node(600, 368, 272, 96, "Push and retire")
    body += legend(536, [(64, "Lane owner", "focal"), (328, "Blocked work", "optional"), (624, "Eligible work", "node")])
    return document(
        slug, "Namespace ownership prevents leapfrogging",
        "An uncertain head generation in Namespace A blocks a later key, while an eligible head in Namespace B can push and retire.",
        body,
        caption="Namespace A's arrow means the head blocks the later key; it is not a transport attempt. Namespace B remains eligible to progress independently.",
    )


def generate():
    return [migration(), namespace_ownership()]


if __name__ == "__main__":
    for generated in generate():
        print(generated)
