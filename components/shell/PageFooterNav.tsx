import { ArrowLeft01Icon, ArrowRight01Icon } from "@hugeicons/core-free-icons";
import { HugeiconsIcon } from "@hugeicons/react";
import Link from "next/link";
import type { ReactNode } from "react";

export type PageFooterLink = {
  name: ReactNode;
  url: string;
};

export type PageFooterNavProps = {
  previous?: PageFooterLink;
  next?: PageFooterLink;
};

export function PageFooterNav({ previous, next }: PageFooterNavProps) {
  if (!previous && !next) return null;

  return (
    <nav aria-label="Pagination" className="grid gap-4 sm:grid-cols-2">
      {previous ? (
        <NeighbourCard direction="previous" link={previous} />
      ) : (
        <span aria-hidden="true" className="hidden sm:block" />
      )}
      {next ? <NeighbourCard direction="next" link={next} /> : null}
    </nav>
  );
}

function NeighbourCard({ direction, link }: { direction: "next" | "previous"; link: PageFooterLink }) {
  const isNext = direction === "next";

  return (
    <Link
      aria-label={`Go to ${direction} page: ${toLabel(link.name)}`}
      className={`bg-surface shadow-surface hover:bg-surface-hover flex items-center gap-3 rounded-2xl p-4 no-underline transition-colors ${
        isNext ? "flex-row-reverse text-end" : ""
      }`}
      href={link.url}
    >
      <HugeiconsIcon
        aria-hidden
        className="text-muted size-4 shrink-0"
        icon={isNext ? ArrowRight01Icon : ArrowLeft01Icon}
        strokeWidth={1.5}
      />
      <span className="min-w-0">
        <span className="text-muted block text-xs leading-[1.125rem]">{isNext ? "Next" : "Previous"}</span>
        <span className="text-foreground block text-sm leading-5 font-medium">{link.name}</span>
      </span>
    </Link>
  );
}

function toLabel(name: ReactNode): string {
  return typeof name === "string" || typeof name === "number" ? String(name) : "page";
}
