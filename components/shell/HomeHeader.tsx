import Link from "next/link";

import { StoreLockup } from "@/components/brand/StoreLockup";
import { ThemeSwitch } from "@/components/shell/ThemeSwitch";
import { gitHubRepo } from "@/lib/nav";

const linkClass =
  "text-muted hover:text-foreground flex min-h-8 pointer-coarse:min-h-11 items-center rounded-lg px-2 text-sm leading-5 font-medium no-underline transition-colors";

export function HomeHeader() {
  return (
    <header className="mx-auto flex h-16 w-full max-w-[75rem] items-center gap-3 px-4 sm:px-6">
      <StoreLockup className="shrink-0" />
      <nav aria-label="Site" className="ms-auto flex items-center gap-1 sm:gap-2">
        <Link className={linkClass} href="/docs/store6/overview">Docs</Link>
        <a className={`${linkClass} max-[24rem]:hidden`} href={gitHubRepo.href} rel="noopener noreferrer" target="_blank">GitHub</a>
      </nav>
      <ThemeSwitch />
    </header>
  );
}
