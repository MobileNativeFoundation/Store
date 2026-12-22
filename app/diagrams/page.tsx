import type { Metadata } from "next";

import { AppShell } from "@/components/shell/AppShell";
import { source } from "@/lib/source";
import { loadStoreDiagram, storeDiagramIds } from "@/lib/store-diagrams";

import styles from "./styles.module.css";

const description = "Explore Store architecture, data flows, and lifecycle diagrams.";

export const metadata: Metadata = { title: "Diagrams", description };

export default async function DiagramsPage() {
  const diagrams = await Promise.all(
    storeDiagramIds.map(async (id) => ({ id, ...await loadStoreDiagram(id) })),
  );

  return (
    <AppShell currentPath="/diagrams" pageTree={source.pageTree} version="store6">
      <article className="w-full min-w-0 max-w-5xl">
        <header className="mb-8 space-y-3">
          <h1 id="page-title">Diagrams</h1>
          <p className="text-muted text-lg leading-7">{description}</p>
        </header>
        <ul className="flex flex-col gap-4" role="list">
          {diagrams.map(({ id, svg, title, description }) => (
            <li key={id} className={styles.row} data-diagram={id}>
              <div
                aria-hidden="true"
                inert
                className={`store-designed-diagram ${styles.thumbnail}`}
                dangerouslySetInnerHTML={{ __html: svg }}
              />
              <div className="min-w-0">
                <h2 className="text-lg leading-7 font-semibold">
                  <a
                    className={styles.titleLink}
                    href={`/diagrams/${id}.html`}
                    target="_blank"
                    rel="noopener noreferrer"
                    aria-label={`${title} (opens in a new tab)`}
                  >
                    {title}
                  </a>
                </h2>
                <p className="text-muted mt-1 text-sm leading-5">{description}</p>
              </div>
            </li>
          ))}
        </ul>
      </article>
    </AppShell>
  );
}
