import type { MetadataRoute } from "next";
import routes from "@/lib/agent-routes.generated.json";
import agentDocs from "@/scripts/agent-docs/config.json";

export default function sitemap(): MetadataRoute.Sitemap {
  return routes.markdown.map((path) => ({ url: `${agentDocs.origin}${path}` }));
}
