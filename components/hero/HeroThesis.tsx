"use client";

import { Link, Typography } from "@heroui/react";

import { HOMEPAGE_GUIDANCE, HOMEPAGE_INTRO, HOMEPAGE_TITLE } from "@/lib/homepage-content";

export function HeroThesis() {
  return (
    <header className="flex max-w-xl flex-col items-start">
      <Typography className="text-sm leading-5 font-medium text-accent-strong" type="body-sm">
        Store 6
      </Typography>
      <Typography.Heading
        className="mt-3 max-w-[16ch] text-4xl leading-[1.15] font-semibold tracking-[-0.02em] text-foreground sm:text-5xl xl:text-[3.5rem]"
        id="hero-thesis"
        level={1}
      >
        {HOMEPAGE_TITLE}
      </Typography.Heading>
      <Typography.Paragraph className="mt-6 max-w-lg text-lg leading-7 text-muted">
        {HOMEPAGE_INTRO}
      </Typography.Paragraph>
      <Typography.Paragraph className="mt-4 max-w-lg text-base leading-7 text-muted">
        {HOMEPAGE_GUIDANCE}
      </Typography.Paragraph>
      <div className="mt-8 flex flex-wrap items-center gap-3">
        <Link
          className="inline-flex min-h-10 w-fit items-center rounded-3xl bg-accent px-4 text-sm font-medium text-accent-foreground no-underline transition-colors hover:bg-accent-hover hover:no-underline"
          href="/docs/store6/quickstart"
        >
          Build your first store
        </Link>
        <Link
          className="inline-flex min-h-10 w-fit items-center rounded-3xl bg-default px-4 text-sm font-medium text-default-foreground no-underline transition-colors hover:bg-default-hover hover:no-underline"
          href="/docs/store6/overview"
        >
          Explore Store 6
        </Link>
        <Link
          className="inline-flex min-h-10 w-fit items-center px-2 text-sm font-medium text-link underline decoration-control-border underline-offset-4 hover:decoration-current"
          href="/docs/store6/concepts/read-contract#failure-trace-invalidated-persisted-data"
        >
          Read the failure trace
        </Link>
      </div>
    </header>
  );
}
