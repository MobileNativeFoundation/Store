import type { MetadataRoute } from "next";

import agentDocs from "@/scripts/agent-docs/config.json";

export default function robots(): MetadataRoute.Robots {
  return { rules: { userAgent: "*", allow: "/" }, sitemap: `${agentDocs.origin}/sitemap.xml` };
}
