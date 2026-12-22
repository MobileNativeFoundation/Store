"use client";

import { FloatingToc } from "@heroui-pro/react/floating-toc";
import { ArrowDown01Icon } from "@hugeicons/core-free-icons";
import { HugeiconsIcon } from "@hugeicons/react";
import { useEffect, useId, useRef, useState } from "react";

export type TocEntry = {
  level: number;
  title: string;
  url: string;
};

type OutlineProps = {
  activeUrl: string | null;
  entries: TocEntry[];
};

/** Hash links would scroll by themselves, but focus must also move to the section. */
function focusSection(url: string) {
  const id = getSectionId(url);
  const section = id ? document.getElementById(id) : null;
  if (!section) return false;

  window.location.hash = url;
  section.scrollIntoView({ block: "start", behavior: "instant" });
  if (!section.hasAttribute("tabindex")) section.setAttribute("tabindex", "-1");
  section.focus({ preventScroll: true });
  return true;
}

/**
 * Interactive part of OnThisPage. Wide screens get a persistent list beside the article.
 * `compact` renders the forms for narrower screens: a floating trigger in the
 * margin from 768px, and a disclosure card above the content on phones.
 */
export function PageOutline({ compact, entries }: { compact: boolean; entries: TocEntry[] }) {
  const activeUrl = useActiveSection(entries);
  if (!compact) return <OutlineRail activeUrl={activeUrl} entries={entries} />;

  return (
    <>
      <OutlineCard activeUrl={activeUrl} entries={entries} />
      <FloatingOutline activeUrl={activeUrl} entries={entries} />
    </>
  );
}

function OutlineLinks({ activeUrl, entries, onNavigate }: OutlineProps & { onNavigate?: () => void }) {
  return (
    <ul className="flex flex-col">
      {entries.map((entry) => {
        const isActive = activeUrl === entry.url;
        return (
          <li key={entry.url}>
            <a
              aria-current={isActive ? "location" : undefined}
              className={`block rounded-xl px-3 py-1.5 text-sm leading-5 no-underline transition-colors [overflow-wrap:anywhere] ${
                isActive ? "text-accent-soft-foreground" : "text-muted hover:text-foreground"
              }`}
              href={entry.url}
              onClick={(event) => {
                if (event.metaKey || event.ctrlKey || event.shiftKey) return;
                if (!focusSection(entry.url)) return;
                event.preventDefault();
                onNavigate?.();
              }}
              style={{ paddingInlineStart: `${0.75 * entry.level}rem` }}
            >
              {entry.title}
            </a>
          </li>
        );
      })}
    </ul>
  );
}

function OutlineRail(props: OutlineProps) {
  const headingId = useId();
  return (
    <nav aria-labelledby={headingId}>
      <p className="text-foreground px-3 pb-2 text-sm leading-5 font-medium" id={headingId}>On this page</p>
      <OutlineLinks {...props} />
    </nav>
  );
}

function OutlineCard(props: OutlineProps) {
  const [open, setOpen] = useState(false);
  const panelId = useId();
  if (props.entries.length < 2) return null;

  return (
    <nav aria-label="On this page" className="bg-surface shadow-surface rounded-2xl md:hidden">
      <button
        aria-controls={panelId}
        aria-expanded={open}
        className="text-foreground flex min-h-11 w-full items-center justify-between gap-3 rounded-2xl px-4 py-3 text-sm leading-5 font-medium"
        onClick={() => setOpen((value) => !value)}
        type="button"
      >
        On this page
        <HugeiconsIcon
          aria-hidden
          className={`text-muted size-4 shrink-0 transition-transform ${open ? "rotate-180" : ""}`}
          icon={ArrowDown01Icon}
          strokeWidth={1.5}
        />
      </button>
      <div className="px-1 pb-2" hidden={!open} id={panelId}>
        <OutlineLinks {...props} onNavigate={() => setOpen(false)} />
      </div>
    </nav>
  );
}

function FloatingOutline({ activeUrl, entries }: OutlineProps) {
  const headingId = useId();
  const panelId = useId();
  const [open, setOpen] = useState(false);
  const triggerRef = useRef<HTMLSpanElement>(null);
  const panelRef = useRef<HTMLElement>(null);
  const focusOnOpen = useRef(false);
  const suppressFocusOpen = useRef(false);
  function handleOpenChange(nextOpen: boolean) {
    if (nextOpen && suppressFocusOpen.current) return;
    // A hover-close timer must not dismiss the panel while navigating it by keyboard.
    if (!nextOpen && panelRef.current?.contains(document.activeElement)) return;
    setOpen(nextOpen);
  }

  function focusActiveItem() {
    const panel = panelRef.current;
    (panel?.querySelector<HTMLButtonElement>('[aria-current="location"]') ?? panel?.querySelector<HTMLButtonElement>('button'))?.focus();
  }

  function navigateToSection(url: string) {
    setOpen(false);
    requestAnimationFrame(() => focusSection(url));
  }

  return (
    <div className="store-floating-toc hidden md:block xl:hidden">
      <FloatingToc placement="right" open={open} onOpenChange={handleOpenChange}>
        <FloatingToc.Trigger
          ref={triggerRef}
          aria-label="On this page"
          aria-expanded={open}
          aria-controls={open ? panelId : undefined}
          className="store-floating-toc__trigger"
          onKeyDown={(event) => {
            if (event.key === "Enter" || event.key === " ") {
              suppressFocusOpen.current = false;
              focusOnOpen.current = true;
              setOpen(true);
              focusActiveItem();
            }
            if (event.key === "Escape") {
              suppressFocusOpen.current = true;
              setOpen(false);
            }
          }}
          onPointerEnter={() => { suppressFocusOpen.current = false; }}
          onPointerDown={() => {
            suppressFocusOpen.current = false;
            focusOnOpen.current = false;
          }}
          onBlur={() => { suppressFocusOpen.current = false; }}
        >
          {entries.map((entry) => (
            <FloatingToc.Bar key={entry.url} active={activeUrl === entry.url} level={entry.level} aria-hidden="true" />
          ))}
        </FloatingToc.Trigger>
        <FloatingToc.Content containerPadding={12} className="store-floating-toc__content" onOpenChange={setOpen}>
          <nav
            id={panelId}
            aria-labelledby={headingId}
            ref={(node) => {
              panelRef.current = node;
              if (node && focusOnOpen.current) {
                focusOnOpen.current = false;
                focusActiveItem();
              }
            }}
            onBlur={(event) => {
              if (!event.currentTarget.contains(event.relatedTarget) && event.relatedTarget !== triggerRef.current) {
                setOpen(false);
              }
            }}
            onKeyDown={(event) => {
              if (event.key === "Escape") {
                event.preventDefault();
                event.stopPropagation();
                suppressFocusOpen.current = true;
                triggerRef.current?.focus({ preventScroll: true });
                setOpen(false);
              }
            }}
          >
            <p id={headingId} className="px-3 py-2 text-sm font-semibold text-foreground">On this page</p>
            {entries.map((entry) => (
              <FloatingToc.Item
                key={entry.url}
                active={activeUrl === entry.url}
                level={entry.level}
                aria-current={activeUrl === entry.url ? "location" : undefined}
                onClick={() => navigateToSection(entry.url)}
              >
                {entry.title}
              </FloatingToc.Item>
            ))}
          </nav>
        </FloatingToc.Content>
      </FloatingToc>
    </div>
  );
}

function useActiveSection(entries: TocEntry[]): string | null {
  const [activeUrl, setActiveUrl] = useState<string | null>(null);

  useEffect(() => {
    const sections = entries.flatMap((item) => {
      const id = getSectionId(item.url);
      const element = id ? document.getElementById(id) : null;
      return element ? [{ element, url: item.url }] : [];
    });

    function selectFromViewport() {
      const readingLine = 96;
      const passed = sections.filter(
        ({ element }) => element.getBoundingClientRect().top <= readingLine,
      );
      const visible = sections.find(({ element }) => {
        const bounds = element.getBoundingClientRect();
        return bounds.bottom > readingLine && bounds.top < window.innerHeight * 0.45;
      });

      setActiveUrl(passed.at(-1)?.url ?? visible?.url ?? null);
    }

    function selectFromHash() {
      const hashId = getSectionId(window.location.hash);
      const match = hashId
        ? sections.find(({ element }) => element.id === hashId)
        : undefined;
      if (match) setActiveUrl(match.url);
      else selectFromViewport();
    }

    window.addEventListener("hashchange", selectFromHash);

    if (window.location.hash) selectFromHash();
    else selectFromViewport();

    if (!("IntersectionObserver" in window)) {
      return () => window.removeEventListener("hashchange", selectFromHash);
    }

    const observer = new IntersectionObserver(selectFromViewport, {
      rootMargin: "-96px 0px -55% 0px",
      threshold: [0, 1],
    });
    sections.forEach(({ element }) => observer.observe(element));

    return () => {
      observer.disconnect();
      window.removeEventListener("hashchange", selectFromHash);
    };
  }, [entries]);

  return activeUrl;
}

function getSectionId(url: string): string | null {
  const hashIndex = url.indexOf("#");
  if (hashIndex < 0 || hashIndex === url.length - 1) return null;

  try {
    return decodeURIComponent(url.slice(hashIndex + 1));
  } catch {
    return url.slice(hashIndex + 1);
  }
}
