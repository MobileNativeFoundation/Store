/** Shared row for sidebar pages and footer links. */
export function sidebarLinkClass(isCurrent = false): string {
  const state = isCurrent
    ? "bg-accent-soft font-medium text-accent-soft-foreground"
    : "text-foreground hover:bg-default";
  return `flex min-h-9 pointer-coarse:min-h-11 w-full items-center gap-3 rounded-2xl px-3 py-1.5 text-sm leading-5 no-underline transition-colors ${state}`;
}
