import { gitHubRepo } from "@/lib/nav";

/** Opens a new issue that names the page, so a report needs no further context. */
export function PageFeedback({ title }: { title: string }) {
  const issueTitle = encodeURIComponent(`Docs: ${title}`);

  return (
    <p className="border-separator border-t pt-4 text-xs leading-[1.125rem]">
      <a
        className="text-muted hover:text-foreground underline underline-offset-4 transition-colors"
        href={`${gitHubRepo.href}/issues/new?title=${issueTitle}`}
        rel="noopener noreferrer"
        target="_blank"
      >
        Report an issue
      </a>
    </p>
  );
}
