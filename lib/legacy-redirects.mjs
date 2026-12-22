/**
 * Redirects for addresses that the previous docs site at
 * store.mobilenativefoundation.org served and this site doesn't.
 */

/** Section addresses that opened the first page of the section. */
const sections = {
  "/docs/best-practices": "/docs/best-practices/store5/overview",
  "/docs/best-practices/store5": "/docs/best-practices/store5/overview",
  "/docs/community": "/docs/community/overview",
  "/docs/concepts": "/docs/concepts/store5/overview",
  "/docs/concepts/store5": "/docs/concepts/store5/overview",
  "/docs/use-cases": "/docs/use-cases/store5/overview",
  "/docs/use-cases/store5": "/docs/use-cases/store5/overview",
  "/developer-newsletter": "/developer-newsletter/overview",
  "/release-notes": "/release-notes/overview",
};

/** The Cookbook page only said "Coming soon". The use case guides are the closest match. */
const cookbook = {
  "/cookbook": "/docs/use-cases/store5/overview",
  "/cookbook/overview": "/docs/use-cases/store5/overview",
  "/cookbook/overview.md": "/agent-markdown/docs/use-cases/store5/overview.md",
};

/** Navigation entries that opened a recording on another site. */
const talks = {
  "/docs/community/store-4-kotlin-conf-2019": "https://youtu.be/raWdIwsDe-g?feature=shared",
  "/docs/community/store-5-droidcon-sf-2023":
    "https://www.droidcon.com/2023/07/20/meet-store5-a-kotlin-multiplatform-library-for-building-network-resilient-applications/",
  "/docs/community/store-5-talking-kotlin-2023": "https://youtu.be/a32Otwx7c0w?feature=shared",
  "/docs/community/storex-paging-droidcon-sf-2024":
    "https://www.droidcon.com/2024/07/17/reimagining-pagination-in-kotlin-multiplatform-meet-storex-paging/",
  "/docs/community/storex-paging-droidcon-nyc-2024":
    "https://www.droidcon.com/2024/10/17/modern-paging-at-scale-storex-compose/",
};

/**
 * @param {string[]} previousUrls Page addresses in the previous site's sitemap.
 * @returns {{ source: string, destination: string, permanent: true }[]}
 */
export function legacyRedirects(previousUrls) {
  // The previous site served each page as Markdown at its address plus ".md".
  const markdown = previousUrls.map((url) => {
    const { pathname } = new URL(url);
    return [`${pathname}.md`, pathname.startsWith("/docs/") ? `/agent-markdown${pathname}.md` : pathname];
  });
  return [...Object.entries({ ...sections, ...cookbook, ...talks }), ...markdown]
    .map(([source, destination]) => ({ source, destination, permanent: true }));
}
