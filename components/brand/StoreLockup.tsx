import Link from "next/link";

import { StoreMark } from "@/components/brand/StoreMark";

/** Mark, product name, and descriptor, as set in the docs kit's brand lockup. */
export function StoreLockup({ className, withDescriptor = false }: { className?: string; withDescriptor?: boolean }) {
  return (
    <Link
      aria-label={withDescriptor ? "Store Documentation home" : "Store home"}
      className={`flex min-w-0 items-center gap-3 rounded-lg pointer-coarse:min-h-11 no-underline ${className ?? ""}`}
      href="/"
    >
      <StoreMark className="size-6 shrink-0" />
      <span className="flex min-w-0 flex-col">
        <span className="text-foreground text-sm leading-5 font-semibold">Store</span>
        {withDescriptor ? <span className="text-muted text-xs leading-[1.125rem]">Documentation</span> : null}
      </span>
    </Link>
  );
}
