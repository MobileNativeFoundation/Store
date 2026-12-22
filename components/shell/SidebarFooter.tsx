import { HelpCircleIcon, Mail01Icon, SourceCodeIcon, TransactionHistoryIcon } from "@hugeicons/core-free-icons";
import { HugeiconsIcon } from "@hugeicons/react";
import Link from "next/link";

import { GithubInfo } from "@/components/shell/GithubInfo";
import { sidebarLinkClass } from "@/components/shell/sidebar-styles";
import { sidebarFooterLinks } from "@/lib/nav";

const icons = {
  "api-reference": SourceCodeIcon,
  "developer-newsletter": Mail01Icon,
  "release-notes": TransactionHistoryIcon,
  support: HelpCircleIcon,
};

export function SidebarFooter({ currentPath }: { currentPath: string }) {
  return (
    <nav aria-label="Project" className="px-3 pt-2 pb-4">
      <ul className="flex flex-col gap-0.5">
        {sidebarFooterLinks.map((link) => {
          const isCurrent = link.href === currentPath;
          // The API reference is static HTML outside the app router.
          const LinkElement = link.id === "api-reference" ? "a" : Link;
          return (
            <li key={link.id}>
              <LinkElement
                aria-current={isCurrent ? "page" : undefined}
                className={sidebarLinkClass(isCurrent)}
                href={link.href}
              >
                <HugeiconsIcon
                  aria-hidden
                  className={`size-4 shrink-0 ${isCurrent ? "" : "text-muted"}`}
                  icon={icons[link.id]}
                  strokeWidth={1.5}
                />
                {link.label}
              </LinkElement>
            </li>
          );
        })}
        <li>
          <GithubInfo />
        </li>
      </ul>
    </nav>
  );
}
