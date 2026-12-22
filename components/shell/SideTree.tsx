"use client";

import type * as PageTree from "fumadocs-core/page-tree";
import {
  ArrowRight01Icon,
  ArrowUpRight01Icon,
  BookOpen01Icon,
  CheckmarkBadge01Icon,
  Compass01Icon,
  CubeIcon,
  Folder01Icon,
  LibraryIcon,
  PencilEdit02Icon,
  PlugSocketIcon,
  Robot01Icon,
  Rocket01Icon,
  Route01Icon,
  SourceCodeIcon,
} from "@hugeicons/core-free-icons";
import { HugeiconsIcon } from "@hugeicons/react";
import Link from "next/link";
import {
  isValidElement,
  useEffect,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from "react";

import { sidebarLinkClass } from "@/components/shell/sidebar-styles";

export type SideTreeProps = {
  currentPath: string;
  tree: PageTree.Root;
};

/** Section names come from the separators in content/docs meta.json files. */
const sectionIcons: Record<string, typeof Folder01Icon> = {
  "Agents & LLMs": Robot01Icon,
  "Best Practices": CheckmarkBadge01Icon,
  Concepts: CubeIcon,
  Foundations: CubeIcon,
  "Getting Started": Rocket01Icon,
  Guides: BookOpen01Icon,
  Integrations: PlugSocketIcon,
  Migration: Route01Icon,
  Mutations: PencilEdit02Icon,
  Project: Folder01Icon,
  Reference: SourceCodeIcon,
  Resources: LibraryIcon,
  "Use Cases": Compass01Icon,
};

const sectionLabelClass =
  "text-muted flex w-full items-center gap-2 px-2 py-1.5 text-xs leading-4 font-medium";

/**
 * Docs navigation tree from the docs kit. Each section has an icon and a label.
 * Core sections always show their pages. Other sections start collapsed and have
 * a chevron.
 */
export function SideTree({ currentPath, tree }: SideTreeProps) {
  const pathFolderIds = useMemo(
    () => getFolderIdsContaining(tree.children, currentPath),
    [tree.children, currentPath],
  );
  const [expandedIds, setExpandedIds] = useState<ReadonlySet<string>>(pathFolderIds);
  const navRef = useRef<HTMLElement>(null);

  useEffect(() => {
    setExpandedIds((previous) => {
      const merged = new Set(previous);
      for (const id of pathFolderIds) merged.add(id);
      return merged;
    });
  }, [pathFolderIds]);

  // Each page mounts a new sidebar, so bring the current page back into its view before paint.
  useLayoutEffect(() => {
    const scroller = getScrollContainer(navRef.current);
    const current = navRef.current?.querySelector<HTMLElement>('[aria-current="page"]');
    if (!scroller || !current) return;
    const overflow = current.getBoundingClientRect().bottom - scroller.getBoundingClientRect().bottom;
    if (overflow > 0) scroller.scrollTop += overflow + scroller.clientHeight / 2;
  }, [currentPath]);

  const toggle = (id: string) => {
    setExpandedIds((previous) => {
      const next = new Set(previous);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  };

  return (
    <nav aria-label="Documentation" className="flex flex-col gap-3" ref={navRef}>
      {renderTopLevel(tree.children, { currentPath, expandedIds, toggle })}
    </nav>
  );
}

/** The tree scrolls inside the sidebar, or with the whole drawer on short screens. */
function getScrollContainer(element: HTMLElement | null): HTMLElement | null {
  for (let node = element?.parentElement; node && node !== document.body; node = node.parentElement) {
    if (/auto|scroll/.test(getComputedStyle(node).overflowY)) return node;
  }
  return null;
}

type RenderContext = {
  currentPath: string;
  expandedIds: ReadonlySet<string>;
  toggle: (id: string) => void;
};

function renderTopLevel(nodes: PageTree.Node[], context: RenderContext): ReactNode[] {
  const sections: ReactNode[] = [];
  let looseItems: ReactNode[] = [];
  let looseKey = "";

  const flushLoose = () => {
    if (looseItems.length === 0) return;
    sections.push(
      <ul key={`loose-${looseKey}`} className="flex flex-col gap-0.5">
        {looseItems}
      </ul>,
    );
    looseItems = [];
  };

  nodes.forEach((node, index) => {
    const id = getNodeId(node, [index]);

    if (node.type === "folder" && !node.index) {
      flushLoose();
      sections.push(<Section key={id} context={context} folder={node} id={id} path={[index]} />);
      return;
    }

    looseKey = id;
    looseItems.push(renderNode(node, [index], context));
  });

  flushLoose();
  return sections;
}

function renderNode(
  node: PageTree.Node,
  path: number[],
  context: RenderContext,
): ReactNode {
  const id = getNodeId(node, path);

  if (node.type === "separator") return null;

  if (node.type === "page") {
    return (
      <li key={id}>
        <PageLink currentPath={context.currentPath} page={node} />
      </li>
    );
  }

  return <FolderRow key={id} context={context} folder={node} id={id} path={path} />;
}

function Section({ context, folder, id, path }: FolderProps) {
  const name = toText(folder.name, "Section");
  const isExpanded = folder.defaultOpen || context.expandedIds.has(id);
  const label = (
    <>
      <HugeiconsIcon
        aria-hidden
        className="size-4 shrink-0"
        icon={sectionIcons[name] ?? Folder01Icon}
        strokeWidth={1.5}
      />
      <span className="min-w-0 flex-1 truncate text-start">{folder.name}</span>
    </>
  );

  return (
    <section>
      <h3>
        {folder.defaultOpen ? (
          <span className={sectionLabelClass}>{label}</span>
        ) : (
          <button
            aria-expanded={isExpanded}
            className={`${sectionLabelClass} pointer-coarse:min-h-11 hover:bg-default hover:text-foreground rounded-lg transition-colors`}
            onClick={() => context.toggle(id)}
            type="button"
          >
            {label}
            <Chevron isExpanded={isExpanded} />
          </button>
        )}
      </h3>
      {isExpanded ? (
        <ul className="mt-1 flex flex-col gap-0.5">
          {folder.children.map((child, childIndex) =>
            renderNode(child, [...path, childIndex], context),
          )}
        </ul>
      ) : null}
    </section>
  );
}

type FolderProps = {
  context: RenderContext;
  folder: PageTree.Folder;
  id: string;
  path: number[];
};

function Chevron({ isExpanded }: { isExpanded: boolean }) {
  return (
    <HugeiconsIcon
      aria-hidden
      className={`size-3 shrink-0 transition-transform ${isExpanded ? "rotate-90" : ""}`}
      icon={ArrowRight01Icon}
      strokeWidth={1.5}
    />
  );
}

function FolderRow({ context, folder, id, path }: FolderProps) {
  const isExpanded = context.expandedIds.has(id);
  const chevron = <Chevron isExpanded={isExpanded} />;
  const isIndexCurrent = folder.index?.url === context.currentPath;

  return (
    <li>
      {folder.index ? (
        <span className="flex items-center gap-0.5">
          <PageLink
            className="flex-1"
            currentPath={context.currentPath}
            page={folder.index}
            label={folder.name}
          />
          <button
            aria-expanded={isExpanded}
            aria-label={`Toggle ${toText(folder.name, "section")}`}
            className={`text-muted hover:bg-default hover:text-foreground rounded-lg p-1.5 pointer-coarse:p-4 transition-colors ${isIndexCurrent ? "text-accent-soft-foreground" : ""}`}
            onClick={() => context.toggle(id)}
            type="button"
          >
            {chevron}
          </button>
        </span>
      ) : (
        <button
          aria-expanded={isExpanded}
          className={sidebarLinkClass()}
          onClick={() => context.toggle(id)}
          type="button"
        >
          <span className="min-w-0 flex-1 truncate text-start">{folder.name}</span>
          {chevron}
        </button>
      )}
      {isExpanded ? (
        <ul className="mt-0.5 flex flex-col gap-0.5 ps-4">
          {folder.children.map((child, childIndex) =>
            renderNode(child, [...path, childIndex], context),
          )}
        </ul>
      ) : null}
    </li>
  );
}

function PageLink({
  className,
  currentPath,
  label,
  page,
}: {
  className?: string;
  currentPath: string;
  label?: ReactNode;
  page: PageTree.Item;
}) {
  const isCurrent = page.url === currentPath;
  const linkClass = `${sidebarLinkClass(isCurrent)} ${className ?? ""}`;
  const content = (
    <>
      <span className="min-w-0 flex-1 truncate">{label ?? page.name}</span>
      {page.external ? (
        <HugeiconsIcon aria-hidden className="text-muted size-3 shrink-0" icon={ArrowUpRight01Icon} strokeWidth={1.5} />
      ) : null}
    </>
  );

  // Documentation and the diagram gallery support client navigation;
  // standalone Dokka reference pages and external sites need a full navigation.
  if (page.external || (!page.url.startsWith("/docs") && page.url !== "/diagrams")) {
    return (
      <a
        className={linkClass}
        href={page.url}
        rel={page.external ? "noopener noreferrer" : undefined}
        target={page.external ? "_blank" : undefined}
      >
        {content}
      </a>
    );
  }

  return (
    <Link
      aria-current={isCurrent ? "page" : undefined}
      className={linkClass}
      href={page.url}
    >
      {content}
    </Link>
  );
}

function getFolderIdsContaining(
  nodes: PageTree.Node[],
  currentPath: string,
  ancestry: number[] = [],
): Set<string> {
  const ids = new Set<string>();

  nodes.forEach((node, index) => {
    if (node.type !== "folder") return;
    const path = [...ancestry, index];

    if (containsCurrentPage(node, currentPath)) ids.add(getNodeId(node, path));

    for (const id of getFolderIdsContaining(node.children, currentPath, path)) {
      ids.add(id);
    }
  });

  return ids;
}

function containsCurrentPage(folder: PageTree.Folder, currentPath: string): boolean {
  if (folder.index?.url === currentPath) return true;

  return folder.children.some((node) => {
    if (node.type === "page") return node.url === currentPath;
    if (node.type === "folder") return containsCurrentPage(node, currentPath);
    return false;
  });
}

function getNodeId(node: PageTree.Node, path: number[]): string {
  if (node.$id) return node.$id;
  if (node.type === "page") return `page:${node.url}`;
  if (node.type === "folder" && node.$ref?.folder) return `folder:${node.$ref.folder}`;
  if (node.type === "folder" && node.index) return `folder:${node.index.url}`;
  return `${node.type}:${path.join(".")}`;
}

function toText(name: ReactNode, fallback: string): string {
  const text = extractText(name).trim();
  return text || fallback;
}

function extractText(value: ReactNode): string {
  if (typeof value === "string" || typeof value === "number") return String(value);
  if (Array.isArray(value)) return value.map(extractText).join(" ");
  if (isValidElement<{ children?: ReactNode }>(value)) return extractText(value.props.children);
  return "";
}
